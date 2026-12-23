package app.irontap.ui.saisie

import android.content.Context
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshots.Snapshot
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.irontap.donnees.BaseIronTap
import app.irontap.donnees.EntrainementDao
import app.irontap.donnees.EntrainementDao.Suite
import app.irontap.donnees.EtatChrono
import app.irontap.donnees.Horloge
import app.irontap.donnees.ValeursPalier
import app.irontap.donnees.SaisieOnglet
import app.irontap.donnees.RoleSuperset
import app.irontap.donnees.Rir
import app.irontap.logique.HistoriqueExercice
import app.irontap.logique.LigneHistorique
import app.irontap.logique.SeanceHistorique
import app.irontap.ui.ViewModelsDeTest
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Règles de l'écran Saisie série (spec §4.3), sur une base Room en mémoire. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SaisieViewModelTest {

    private val vms = ViewModelsDeTest()
    private lateinit var base: BaseIronTap
    private lateinit var dao: EntrainementDao
    private val brouillon = BrouillonSaisie()

    private val horloge = object : Horloge {
        var realtime = 10_000L
        override fun maintenant(): Instant = Instant.parse("2026-10-12T17:00:00Z")
        override fun realtime() = realtime
    }

    @Before
    fun ouvrir() {
        base = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), BaseIronTap::class.java)
            .build()
        dao = base.entrainements()
    }

    @After
    fun fermer() {
        vms.vider()
        base.close()
        Dispatchers.resetMain()
    }

    /** Toasts affichés : le temps virtuel du test les efface aussitôt, on les relève au passage. */
    private val toasts = CopyOnWriteArrayList<String>()

    /** ViewModel abonné comme par l'écran ; les coroutines du ViewModel s'exécutent sur le dispatcher du test. */
    private fun TestScope.ecran(
        brouillon: BrouillonSaisie = this@SaisieViewModelTest.brouillon,
        attendreToast: suspend (Long, Boolean) -> Unit = { duree, _ -> delay(duree) },
    ): SaisieViewModel {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        return vms.garder(SaisieViewModel(dao, horloge, brouillon, attendreToast)).also { vm ->
            backgroundScope.launch { vm.etat.collect {} }
            backgroundScope.launch { vm.suggestions.collect {} }
            backgroundScope.launch { vm.formulaire.collect { f -> f.toast?.let { if (toasts.lastOrNull() != it) toasts += it } } }
        }
    }

    private suspend fun dernierToast(): String = withContext(Dispatchers.Default) {
        withTimeout(5_000) {
            while (toasts.isEmpty()) delay(10)
            toasts.last()
        }
    }

    /** Attend (en temps réel : Room écrit sur ses propres fils) que [condition] soit vraie. */
    private suspend fun <T> StateFlow<T>.attendre(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(5_000) { first(condition) } }

    private suspend fun SaisieViewModel.enCours() = etat.attendre { it is EtatSaisie.EnCours } as EtatSaisie.EnCours

    private fun SaisieViewModel.saisir(nom: String? = null, poids: String? = null, repetitions: String? = null) {
        nom?.let(this.nom::setTextAndPlaceCursorAtEnd)
        poids?.let(this.poids::setTextAndPlaceCursorAtEnd)
        repetitions?.let(this.repetitions::setTextAndPlaceCursorAtEnd)
        // Hors composition, les `snapshotFlow` ne voient les modifications qu'une fois notifiées.
        Snapshot.sendApplyNotifications()
    }

    private suspend fun creer() = checkNotNull(dao.creerEntrainement(LocalDate.of(2026, 10, 12), "Dos", horloge.maintenant()))

    @Test
    fun `sans nom ni repetitions, rien n'est enregistre et les champs sont signales`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()

        vm.saisir(poids = "40")
        vm.enregistrer(Suite.NouvelleSerie)

        assertEquals(Formulaire(erreurNom = true, erreurRepetitions = true), vm.formulaire.value)
        assertTrue(dao.lireComplet(id)!!.exercices.isEmpty())
        assertEquals(EtatChrono(id), dao.lireChrono(id))

        // L'erreur disparaît dès que le champ est modifié.
        vm.saisir(nom = "S")
        assertFalse(vm.formulaire.value.erreurNom)
        assertTrue(vm.formulaire.value.erreurRepetitions)
        vm.ajouterAuxRepetitions(5)
        Snapshot.sendApplyNotifications()
        assertFalse(vm.formulaire.value.erreurRepetitions)
    }

    @Test
    fun `nouvelle serie, puis nouvel exercice`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()

        vm.saisir(nom = "Squat", poids = "41,3", repetitions = "8")
        horloge.realtime = 50_000
        vm.enregistrer(Suite.NouvelleSerie)

        val apresSerie = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true } as EtatSaisie.EnCours
        assertEquals("Squat", apresSerie.nomVerrouille)
        assertEquals(1 to 2, apresSerie.numeroExercice to apresSerie.numeroSerie)
        assertEquals(EtatChrono(id, EtatChrono.Etat.EnCours, demarreA = 50_000), apresSerie.chrono)
        assertEquals("Série 1 enregistrée · 41,25 kg × 8", dernierToast())
        assertEquals("" to "", vm.poids.text.toString() to vm.repetitions.text.toString())
        assertTrue("pas de suggestions pendant le verrouillage", vm.suggestions.value.isEmpty())

        toasts.clear()
        vm.saisir(repetitions = "6")
        vm.enregistrer(Suite.NouvelExercice)

        val apresExercice = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroExercice == 2 } as EtatSaisie.EnCours
        assertFalse(apresExercice.verrouille)
        assertEquals(1, apresExercice.numeroSerie)
        assertEquals("Série 2 enregistrée · PDC × 6", dernierToast())
        assertEquals("", vm.nom.text.toString())
    }

    @Test
    fun `un double appui n'enregistre qu'une serie`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()

        vm.saisir(nom = "Squat", repetitions = "8")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }

        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)
    }

    // --- « Nouvel exercice » sans rien de saisi (DECISIONS.md) ---

    @Test
    fun `nouvel exercice, champs vides et nom verrouille, confirmation puis exercice suivant sans rien enregistrer`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        horloge.realtime = 50_000
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()
        val chrono = dao.lireChrono(id)

        // Appui par erreur sur « Nouvelle série » : rien n'est saisi, « Nouvel exercice » demande confirmation.
        vm.enregistrer(Suite.NouvelExercice)
        assertEquals(PassageExercice.Simple("Squat", 1), vm.formulaire.value.passage)
        assertFalse(vm.formulaire.value.erreurRepetitions)
        vm.annulerPassage()
        assertNull(vm.formulaire.value.passage)
        assertTrue(vm.enCours().verrouille)

        vm.enregistrer(Suite.NouvelExercice)
        horloge.realtime = 90_000
        vm.confirmerPassage()
        val apres = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == false } as EtatSaisie.EnCours
        vm.ecrituresTerminees()
        assertEquals(2 to 1, apres.numeroExercice to apres.numeroSerie)
        assertEquals("", vm.nom.text.toString())
        assertNull(vm.formulaire.value.passage)
        assertEquals(chrono, dao.lireChrono(id))
        assertEquals(listOf("Squat" to 1), dao.lireComplet(id)!!.exercices.map { it.exercice.nom to it.series.size })

        // L'exercice suivant s'enregistre normalement.
        vm.saisir(nom = "Fentes", repetitions = "10")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.nomVerrouille == "Fentes" }
        assertEquals(listOf("Squat", "Fentes"), dao.lireComplet(id)!!.exercices.map { it.exercice.nom })
    }

    @Test
    fun `nouvel exercice, champ partiellement rempli ou palier garde, validation normale`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        // Nom modifiable : rien à passer, les erreurs habituelles.
        vm.enregistrer(Suite.NouvelExercice)
        assertEquals(Formulaire(erreurNom = true, erreurRepetitions = true), vm.formulaire.value)

        vm.saisir(nom = "Squat", repetitions = "5")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()

        vm.saisir(poids = "100")
        vm.enregistrer(Suite.NouvelExercice)
        assertTrue(vm.formulaire.value.erreurRepetitions)
        assertNull(vm.formulaire.value.passage)

        vm.saisir(repetitions = "5")
        vm.degressive()
        vm.paliersGardes(1)
        vm.ecrituresTerminees()
        vm.enregistrer(Suite.NouvelExercice)
        assertTrue(vm.formulaire.value.erreurRepetitions)
        assertNull(vm.formulaire.value.passage)
        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)
    }

    // --- Annuler la dernière série (DECISIONS.md) ---

    /** Toasts qui restent affichés : le temps virtuel ne retire pas l'annulation pendant que le test attend la base. */
    private val toastsPermanents: suspend (Long, Boolean) -> Unit = { _, _ -> awaitCancellation() }

    @Test
    fun `annuler la serie remet ses valeurs dans les champs, le chrono continue`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        horloge.realtime = 50_000
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()
        assertTrue(vm.formulaire.value.toastAnnulable)
        val chrono = EtatChrono(id, EtatChrono.Etat.EnCours, demarreA = 50_000)
        assertEquals(chrono, dao.lireChrono(id))

        horloge.realtime = 53_000
        vm.annulerSerie()
        // Première série de l'exercice : l'exercice disparaît, le nom redevient modifiable, rempli.
        val annulee = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.exercices?.isEmpty() == true } as EtatSaisie.EnCours
        vm.ecrituresTerminees()
        assertFalse(annulee.verrouille)
        assertEquals(1 to 1, annulee.numeroExercice to annulee.numeroSerie)
        assertEquals(listOf("Squat", "100", "5"), vm.valeurs(RoleSuperset.A))
        assertEquals("Série 1 annulée", dernierToast())
        assertFalse(vm.formulaire.value.toastAnnulable)
        assertEquals(chrono, dao.lireChrono(id))

        // Un seul niveau : plus rien à annuler.
        vm.annulerSerie()
        vm.ecrituresTerminees()
        assertEquals("Série 1 annulée", dernierToast())

        vm.saisir(repetitions = "6")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        assertEquals("Série 1 enregistrée · 100 kg × 6", dernierToast())
        assertEquals(listOf(listOf(ValeursPalier(100.0, 6))), dao.lireComplet(id)!!.exercices.single().series.map { it.valeurs })
    }

    @Test
    fun `annuler une degressive suivie de nouvel exercice revient sur l'exercice et ses paliers gardes`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Tirage", poids = "40", repetitions = "15")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()
        vm.saisir(poids = "50", repetitions = "10")
        vm.degressive()
        vm.paliersGardes(1)
        vm.ecrituresTerminees()
        vm.saisir(poids = "30", repetitions = "8")
        vm.enregistrer(Suite.NouvelExercice)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == false }
        vm.ecrituresTerminees()
        assertEquals("", vm.nom.text.toString())

        vm.annulerSerie()
        val etat = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.let { e -> e.verrouille && e.paliersEnCours.size == 1 } == true } as EtatSaisie.EnCours
        vm.ecrituresTerminees()
        assertEquals("Tirage", etat.nomVerrouille)
        assertEquals(1 to 2, etat.numeroExercice to etat.numeroSerie)
        assertEquals("50 kg × 10 ↓ …", etat.chaineDegressive)
        assertEquals(listOf("Tirage", "30", "8"), vm.valeurs(RoleSuperset.A))
        assertEquals("Série 2 annulée", dernierToast())
        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)

        // Corrigée, la série reprend ses paliers.
        vm.saisir(repetitions = "9")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 3 }
        assertEquals("Série 2 enregistrée · 50 kg × 10 ↓ 30 kg × 9", dernierToast())
    }

    @Test
    fun `une autre ecriture retire l'annulation`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()

        vm.saisir(poids = "80", repetitions = "8")
        vm.degressive()
        assertNull(vm.formulaire.value.toast)
        vm.paliersGardes(1)
        vm.ecrituresTerminees()
        vm.annulerSerie()
        vm.ecrituresTerminees()
        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)
        assertEquals(1, dao.lireEnCoursComplet()!!.paliersEnCours.size)
    }

    @Test
    fun `annulation retiree a la fin du toast`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        vm.ecrituresTerminees()
        // Le temps virtuel a déjà écoulé les 5 s du toast.
        vm.formulaire.attendre { it.toast == null }
        vm.annulerSerie()
        vm.ecrituresTerminees()
        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)
    }

    @Test
    fun `terminer enregistre la serie affichee dans le dialogue 4a`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()

        vm.demanderFin()
        assertEquals(DialogueFin.Simple, vm.formulaire.attendre { it.dialogue != null }.dialogue)
        vm.annulerFin()

        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        vm.demanderFin()
        val dialogue = vm.formulaire.attendre { it.dialogue != null }.dialogue
        assertEquals(DialogueFin.AvecSerie(SerieSaisie("Squat", emptyList(), ValeursPalier(100.0, 5))), dialogue)
        assertEquals("100 kg × 5", (dialogue as DialogueFin.AvecSerie).serie.description)

        vm.terminer(avecSerie = true)

        vm.etat.attendre { it == EtatSaisie.Aucun }
        val termine = dao.lireComplet(id)!!
        assertEquals(horloge.maintenant(), termine.entrainement.termineLe)
        assertEquals(listOf(100.0 to 5), termine.exercices.single().series.map { it.paliers.single().let { p -> p.poidsKg to p.repetitions } })
        assertEquals("", vm.nom.text.toString())
    }

    @Test
    fun `terminer sans serie supprime l'entrainement`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()

        vm.demanderFin()
        vm.formulaire.attendre { it.dialogue != null }
        vm.terminer(avecSerie = false)

        vm.etat.attendre { it == EtatSaisie.Aucun }
        assertNull(dao.lireComplet(id))
    }

    @Test
    fun `la saisie est retrouvee apres Retour puis Reprendre, pas sur un nouvel entrainement`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Curl", poids = "12,5")

        // Retour : le ViewModel de l'écran disparaît ; « Reprendre » en crée un nouveau.
        val repris = ecran()
        repris.enCours()
        assertEquals("Curl" to "12,5", repris.nom.text.toString() to repris.poids.text.toString())

        dao.terminer(id, horloge.maintenant())
        creer()
        val nouveau = ecran()
        nouveau.etat.attendre { it is EtatSaisie.EnCours && it.entrainement.id != id }
        assertEquals("" to "", nouveau.nom.text.toString() to nouveau.poids.text.toString())
    }

    /** Entraînement terminé le [date], avec les [series] (poids, répétitions) d'un exercice [nom]. */
    private suspend fun passe(date: LocalDate, libelle: String?, nom: String, vararg series: Pair<Double?, Int>) {
        val id = checkNotNull(dao.creerEntrainement(date, libelle, horloge.maintenant()))
        series.forEach { (poids, reps) -> dao.enregistrerSerie(id, nom, poids, reps, Suite.NouvelleSerie, horloge.maintenant(), 0) }
        dao.terminer(id, horloge.maintenant())
    }

    @Test
    fun `bouton historique, nom d'un autre entrainement, casse et accents ignores, aussi une fois verrouille`() = runTest {
        passe(LocalDate.of(2026, 10, 5), "Dos / biceps", "Tirage vertical", 40.0 to 15)
        val id = creer()
        dao.enregistrerSerie(id, "Développé couché", 50.0, 10, Suite.NouvelExercice, horloge.maintenant(), 0)
        val vm = ecran()
        backgroundScope.launch { vm.historiqueDisponible.collect {} }
        vm.enCours()
        assertFalse(vm.historiqueDisponible.value)

        vm.saisir(nom = "tirage VERTICAL ")
        vm.historiqueDisponible.attendre { it }
        vm.saisir(nom = "Tirage")
        assertFalse(vm.historiqueDisponible.value)
        // Exercice présent seulement dans l'entraînement en cours.
        vm.saisir(nom = "developpe couche")
        assertFalse(vm.historiqueDisponible.value)
        vm.saisir(nom = "")
        assertFalse(vm.historiqueDisponible.value)

    }

    @Test
    fun `bouton historique sur le nom verrouille, champ vide`() = runTest {
        passe(LocalDate.of(2026, 10, 5), "Dos / biceps", "Tirage vertical", 40.0 to 15)
        val id = creer()
        dao.enregistrerSerie(id, "tirage vertical", 40.0, 12, Suite.NouvelleSerie, horloge.maintenant(), 0)
        val vm = ecran()
        backgroundScope.launch { vm.historiqueDisponible.collect {} }

        // Le champ reste vide : seul le nom verrouillé peut faire apparaître le bouton.
        assertEquals("tirage vertical", vm.enCours().nomVerrouille)
        assertEquals("", vm.nom.text.toString())
        vm.historiqueDisponible.attendre { it }
    }

    @Test
    fun `popup historique, seances precedentes, sans toucher a la saisie ni au chrono`() = runTest {
        passe(LocalDate.of(2026, 9, 24), null, "tirage vertical", 37.5 to 12, 40.0 to 10)
        passe(LocalDate.of(2026, 10, 12), "Dos / biceps", "Tirage vertical", 40.0 to 15, 45.0 to 12)
        val id = creer()
        // Série de l'entraînement en cours (chrono relancé) : absente de la popup.
        dao.enregistrerSerie(id, "Tirage vertical", 50.0, 3, Suite.NouvelExercice, horloge.maintenant(), 5_000)
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "TIRAGE vertical", poids = "45", repetitions = "10")
        val chrono = checkNotNull(dao.lireChrono(id))
        assertEquals(EtatChrono.Etat.EnCours, chrono.etat)
        val suggestions = vm.suggestions.value

        vm.ouvrirHistorique()
        val historique = vm.formulaire.attendre { it.historique != null }.historique
        assertEquals(
            HistoriqueExercice(
                "Tirage vertical",
                listOf(
                    SeanceHistorique("Dos / biceps — 12/10/2026", listOf(LigneHistorique("15 × 40 kg"), LigneHistorique("12 × 45 kg"))),
                    SeanceHistorique("24/09/2026", listOf(LigneHistorique("12 × 37,5 kg"), LigneHistorique("10 × 40 kg"))),
                ),
            ),
            historique,
        )

        vm.fermerHistorique()
        assertNull(vm.formulaire.value.historique)
        assertEquals(listOf("TIRAGE vertical", "45", "10"), listOf(vm.nom, vm.poids, vm.repetitions).map { it.text.toString() })
        assertEquals(chrono, dao.lireChrono(id))
        assertEquals(suggestions, vm.suggestions.value)
        assertEquals(1, dao.lireComplet(id)!!.exercices.single().series.size)
    }

    // --- Séries dégressives (spec §4.3.9) ---

    private suspend fun SaisieViewModel.paliersGardes(nombre: Int) =
        etat.attendre { (it as? EtatSaisie.EnCours)?.paliersEnCours?.size == nombre } as EtatSaisie.EnCours

    @Test
    fun `50 x 10, degressive, 30 x 8, degressive, 20 x 6, nouvelle serie donne une seule serie a 3 paliers`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        horloge.realtime = 5_000
        vm.basculerChrono()
        val chrono = EtatChrono(id, EtatChrono.Etat.EnCours, demarreA = 5_000)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.chrono == chrono }

        vm.saisir(nom = "Tirage vertical", poids = "50", repetitions = "10")
        horloge.realtime = 20_000
        vm.degressive()
        val a2 = vm.paliersGardes(1)
        // Nom verrouillé, champs vidés, même numéro de série, chrono intact.
        assertEquals("Tirage vertical", a2.nomVerrouille)
        assertEquals(1 to 1, a2.numeroExercice to a2.numeroSerie)
        assertEquals("50 kg × 10 ↓ …", a2.chaineDegressive)
        assertEquals("" to "", vm.poids.text.toString() to vm.repetitions.text.toString())
        assertEquals(chrono, dao.lireChrono(id))

        vm.saisir(poids = "30", repetitions = "8")
        vm.degressive()
        val a3 = vm.paliersGardes(2)
        assertEquals("50 kg × 10 ↓ 30 kg × 8 ↓ …", a3.chaineDegressive)
        assertEquals(1, a3.numeroSerie)
        assertEquals(chrono, dao.lireChrono(id))
        assertTrue(toasts.isEmpty())

        vm.saisir(poids = "20", repetitions = "6")
        horloge.realtime = 30_000
        vm.enregistrer(Suite.NouvelleSerie)
        val apres = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 } as EtatSaisie.EnCours
        assertTrue(apres.paliersEnCours.isEmpty())
        assertNull(apres.chaineDegressive)
        assertEquals("Série 1 enregistrée · 50 kg × 10 ↓ 30 kg × 8 ↓ 20 kg × 6", dernierToast())
        assertEquals(
            listOf(listOf(ValeursPalier(50.0, 10), ValeursPalier(30.0, 8), ValeursPalier(20.0, 6))),
            dao.lireComplet(id)!!.exercices.single().series.map { it.valeurs },
        )
        assertEquals(EtatChrono(id, EtatChrono.Etat.EnCours, demarreA = 30_000), dao.lireChrono(id))
    }

    @Test
    fun `degressive, meme validation que nouvelle serie`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(poids = "50")
        vm.degressive()
        assertEquals(Formulaire(erreurNom = true, erreurRepetitions = true), vm.formulaire.value)
        assertTrue(checkNotNull(dao.lireEnCoursComplet()).paliersEnCours.isEmpty())
        assertEquals("50", vm.poids.text.toString())
        assertEquals(EtatChrono(id), dao.lireChrono(id))
    }

    @Test
    fun `appli tuee au milieu d'une degressive, les paliers gardes sont restaures`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Tirage vertical", poids = "50", repetitions = "10")
        vm.degressive()
        vm.paliersGardes(1)
        vm.saisir(poids = "30", repetitions = "8")
        vm.degressive()
        vm.paliersGardes(2)

        // Processus tué : ViewModel et brouillon perdus, la base reste.
        vms.vider()
        val reprise = ecran(BrouillonSaisie())
        val etat = reprise.enCours()
        assertEquals("50 kg × 10 ↓ 30 kg × 8 ↓ …", etat.chaineDegressive)
        assertEquals("Tirage vertical", etat.nomVerrouille)
        assertEquals(1, etat.numeroSerie)

        reprise.saisir(poids = "20", repetitions = "6")
        reprise.enregistrer(Suite.NouvelExercice)
        reprise.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroExercice == 2 }
        assertEquals("Série 1 enregistrée · 50 kg × 10 ↓ 30 kg × 8 ↓ 20 kg × 6", dernierToast())
        assertEquals(3, dao.lireComplet(id)!!.exercices.single().series.single().paliers.size)
    }

    @Test
    fun `terminer avec des paliers gardes propose la serie complete`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Tirage vertical", poids = "50", repetitions = "10")
        vm.degressive()
        vm.paliersGardes(1)

        // Champs vides : la série ne garde que les paliers déjà saisis.
        vm.demanderFin()
        val seule = vm.formulaire.attendre { it.dialogue != null }.dialogue as DialogueFin.AvecSerie
        assertEquals(SerieSaisie("Tirage vertical", listOf(ValeursPalier(50.0, 10)), null), seule.serie)
        assertEquals("50 kg × 10", seule.serie.description)
        vm.annulerFin()

        // Palier courant valide : il complète la série.
        vm.saisir(poids = "30", repetitions = "8")
        vm.demanderFin()
        val complete = vm.formulaire.attendre { it.dialogue != null }.dialogue as DialogueFin.AvecSerie
        assertEquals("50 kg × 10 ↓ 30 kg × 8", complete.serie.description)
        vm.terminer(avecSerie = true)

        vm.etat.attendre { it == EtatSaisie.Aucun }
        assertEquals(
            listOf(listOf(ValeursPalier(50.0, 10), ValeursPalier(30.0, 8))),
            dao.lireComplet(id)!!.exercices.single().series.map { it.valeurs },
        )
    }

    @Test
    fun `terminer aussitot apres degressive propose quand meme la serie`() = runTest {
        creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Tirage vertical", poids = "50", repetitions = "10")
        // Sans attendre que l'écran voie le palier gardé. Le dialogue relit la base : un état d'écran en retard
        // proposerait 4b et abandonnerait le palier (course trop brève pour être reproduite ici à coup sûr).
        vm.degressive()
        vm.demanderFin()
        val dialogue = vm.formulaire.attendre { it.dialogue != null }.dialogue
        assertEquals("50 kg × 10", (dialogue as DialogueFin.AvecSerie).serie.description)
    }

    // --- Supersets (spec §4.3.10) ---

    /**
     * Écritures déjà lancées terminées : tant qu'elles s'écrivent, « Nouvelle série », « Dégressive » et les bascules
     * sont ignorées comme un double appui. Leur effet paraît dans l'état avant la fin (la mémorisation du superset
     * suit) : attendre l'état seul rendait les tests instables.
     */
    private suspend fun SaisieViewModel.ecrituresTerminees() =
        withContext(Dispatchers.Default) { withTimeout(5_000) { attendreEcritures() } }

    /** Superset commencé, mémorisation comprise. */
    private suspend fun SaisieViewModel.enSuperset(): EtatSaisie.EnCours {
        val enCours = etat.attendre { (it as? EtatSaisie.EnCours)?.superset != null } as EtatSaisie.EnCours
        ecrituresTerminees()
        return enCours
    }

    private fun SaisieViewModel.saisirOnglet(role: RoleSuperset, nom: String? = null, poids: String? = null, repetitions: String? = null) {
        val champs = champs(role)
        nom?.let(champs.nom::setTextAndPlaceCursorAtEnd)
        poids?.let(champs.poids::setTextAndPlaceCursorAtEnd)
        repetitions?.let(champs.repetitions::setTextAndPlaceCursorAtEnd)
        Snapshot.sendApplyNotifications()
    }

    private fun SaisieViewModel.valeurs(role: RoleSuperset) = champs(role).let { listOf(it.nom, it.poids, it.repetitions).map { c -> c.text.toString() } }

    @Test
    fun `pastille superset avant la premiere serie, puis A et B enregistres ensemble`() = runTest {
        val id = creer()
        val vm = ecran()
        assertTrue(vm.enCours().supersetPossible)
        vm.saisir(nom = "Élévations latérales", poids = "8", repetitions = "15")
        horloge.realtime = 5_000
        vm.basculerChrono()

        vm.commencerSuperset()
        val etat = vm.enSuperset()
        assertFalse(etat.supersetPossible)
        // A reprend le nom et les valeurs déjà saisis ; B est vide.
        assertEquals(RoleSuperset.A, vm.ongletActif)
        assertEquals(listOf("Élévations latérales", "8", "15"), vm.valeurs(RoleSuperset.A))
        assertEquals(listOf("", "", ""), vm.valeurs(RoleSuperset.B))

        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, "Curl marteau", "12", "12")
        vm.basculer(RoleSuperset.A)
        // Chaque onglet garde ses valeurs.
        assertEquals(listOf("Élévations latérales", "8", "15"), vm.valeurs(RoleSuperset.A))
        assertEquals(listOf("Curl marteau", "12", "12"), vm.valeurs(RoleSuperset.B))

        horloge.realtime = 30_000
        vm.enregistrer(Suite.NouvelleSerie)
        val apres = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 } as EtatSaisie.EnCours
        assertEquals("Série 1 enregistrée · A 8 kg × 15 · B 12 kg × 12", dernierToast())
        assertEquals(RoleSuperset.A, vm.ongletActif)
        assertEquals(listOf("", ""), vm.valeurs(RoleSuperset.A).drop(1))
        assertEquals(listOf("", ""), vm.valeurs(RoleSuperset.B).drop(1))
        assertEquals("Élévations latérales", apres.etatSuperset?.nomVerrouille(RoleSuperset.A))
        assertEquals("Curl marteau", apres.etatSuperset?.nomVerrouille(RoleSuperset.B))
        assertEquals("Élévations latérales + Curl marteau · Série 2", apres.ligne)
        assertEquals(EtatChrono(id, EtatChrono.Etat.EnCours, demarreA = 30_000), dao.lireChrono(id))
        assertEquals(
            listOf("Élévations latérales" to listOf(ValeursPalier(8.0, 15)), "Curl marteau" to listOf(ValeursPalier(12.0, 12))),
            dao.lireEnCoursComplet()!!.exercices.map { it.exercice.nom to it.series.single().valeurs },
        )
    }

    @Test
    fun `valeur manquante sur B depuis A, bascule sur B avec l'erreur, rien n'est enregistre`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, nom = "Curl", poids = "12")
        vm.basculer(RoleSuperset.A)

        Snapshot.sendApplyNotifications()
        vm.enregistrer(Suite.NouvelleSerie)
        // La bascule automatique ne fait pas disparaître l'erreur qu'elle vient d'afficher…
        Snapshot.sendApplyNotifications()
        assertEquals(RoleSuperset.B, vm.ongletActif)
        assertEquals(Formulaire(erreurRepetitions = true), vm.formulaire.value)
        assertTrue(dao.lireComplet(id)!!.exercices.isEmpty())
        assertEquals(EtatChrono(id), dao.lireChrono(id))
        // … la saisie dans le champ fautif, si.
        vm.saisirOnglet(RoleSuperset.B, repetitions = "10")
        assertFalse(vm.formulaire.value.erreurRepetitions)
    }

    @Test
    fun `superset memorise apres les ecritures en attente, rien de deja enregistre n'est retabli`() = runTest {
        creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, "Curl", "14", "10")
        vm.degressive()
        // Bascule et passage en arrière-plan aussitôt, pendant l'écriture du palier.
        vm.basculer(RoleSuperset.A)
        vm.memoriserSaisie()
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.paliersEnCours?.size == 1 }
        vm.memoriserSaisie()
        val memorise = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset?.nomB == "Curl" } as EtatSaisie.EnCours
        assertEquals("" to "", memorise.superset!!.poidsB to memorise.superset!!.repetitionsB)
        assertEquals("" to "", dao.lireEnCoursComplet()!!.superset!!.let { it.poidsB to it.repetitionsB })
    }

    @Test
    fun `terminer avec A saisi et B vide, enregistrer A seul`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "12")
        vm.commencerSuperset()
        vm.enSuperset()

        vm.demanderFin()
        val dialogue = vm.formulaire.attendre { it.dialogue != null }.dialogue
        assertEquals(DialogueFin.SupersetIncomplet(RoleSuperset.A, SaisieOnglet("Élévations", 8.0, 12), "8 kg × 12"), dialogue)
        vm.terminer(avecSerie = true)
        vm.etat.attendre { it == EtatSaisie.Aucun }
        assertEquals(
            listOf("Élévations" to listOf(listOf(ValeursPalier(8.0, 12)))),
            dao.lireComplet(id)!!.exercices.map { it.exercice.nom to it.series.map { s -> s.valeurs } },
        )
    }

    @Test
    fun `terminer avec A et B saisis propose la serie complete`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "12")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.saisirOnglet(RoleSuperset.B, "Curl", "12", "10")

        vm.demanderFin()
        val dialogue = vm.formulaire.attendre { it.dialogue != null }.dialogue as DialogueFin.SupersetComplet
        assertEquals("A 8 kg × 12 · B 12 kg × 10", dialogue.description)
        vm.terminer(avecSerie = true)
        vm.etat.attendre { it == EtatSaisie.Aucun }
        assertEquals(listOf("Élévations", "Curl"), dao.lireComplet(id)!!.exercices.map { it.exercice.nom })
    }

    @Test
    fun `nouvel exercice ignore un onglet vide et termine le superset`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.saisirOnglet(RoleSuperset.B, nom = "Curl")

        vm.enregistrer(Suite.NouvelExercice)
        val apres = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.let { e -> e.superset == null && e.exercices.isNotEmpty() } == true } as EtatSaisie.EnCours
        assertEquals("Série 1 enregistrée · A seul · 8 kg × 15", dernierToast())
        assertTrue(apres.supersetPossible)
        assertEquals(listOf("", "", ""), vm.valeurs(RoleSuperset.A))
        assertEquals(listOf("Élévations"), dao.lireComplet(id)!!.exercices.map { it.exercice.nom })
    }

    @Test
    fun `nouvel exercice avec les deux onglets vides, confirmation puis fin du superset sans toast`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.saisirOnglet(RoleSuperset.B, "Curl", "12", "10")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 }
        vm.ecrituresTerminees()
        toasts.clear()
        val chrono = dao.lireChrono(id)

        vm.enregistrer(Suite.NouvelExercice)
        assertEquals(PassageExercice.Superset(1), vm.formulaire.value.passage)
        assertTrue(vm.enCours().superset != null)

        vm.confirmerPassage()
        val apres = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset == null } as EtatSaisie.EnCours
        vm.ecrituresTerminees()
        assertTrue(apres.supersetPossible)
        assertEquals(2 to 1, apres.numeroExercice to apres.numeroSerie)
        assertTrue(toasts.isEmpty())
        assertEquals(chrono, dao.lireChrono(id))
        assertEquals(listOf(1, 1), dao.lireComplet(id)!!.exercices.map { it.series.size })
    }

    @Test
    fun `annuler un tour A seul suivi de nouvel exercice retablit le superset et ses onglets`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.saisirOnglet(RoleSuperset.B, "Curl", "12", "10")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 }
        vm.ecrituresTerminees()
        assertEquals("Série 1 enregistrée · A 8 kg × 15 · B 12 kg × 10", dernierToast())

        vm.saisirOnglet(RoleSuperset.A, poids = "8", repetitions = "12")
        vm.enregistrer(Suite.NouvelExercice)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset == null }
        vm.ecrituresTerminees()
        assertEquals("Série 2 enregistrée · A seul · 8 kg × 12", dernierToast())

        vm.annulerSerie()
        val etat = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset != null } as EtatSaisie.EnCours
        vm.ecrituresTerminees()
        assertEquals(2, etat.etatSuperset?.tour)
        assertEquals(RoleSuperset.A, vm.ongletActif)
        assertEquals(listOf("Élévations", "8", "12"), vm.valeurs(RoleSuperset.A))
        assertEquals(listOf("Curl", "", ""), vm.valeurs(RoleSuperset.B))
        assertEquals("Série 2 annulée", dernierToast())
        assertEquals(listOf(1, 1), dao.lireComplet(id)!!.exercices.map { it.series.size })
        // Valeurs rétablies mémorisées : elles survivraient à un kill.
        assertEquals("12", dao.lireEnCoursComplet()!!.superset?.repetitionsA)

        vm.saisirOnglet(RoleSuperset.B, poids = "12", repetitions = "9")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 3 }
        assertEquals("Série 2 enregistrée · A 8 kg × 12 · B 12 kg × 9", dernierToast())
    }

    @Test
    fun `degressive sur l'onglet actif d'un superset`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, "Curl", "14", "10")
        vm.degressive()
        val etat = vm.etat.attendre { (it as? EtatSaisie.EnCours)?.paliersEnCours?.size == 1 } as EtatSaisie.EnCours
        // Le palier paraît avant que le superset soit mémorisé : « Nouvelle série » serait ignorée d'ici là.
        vm.ecrituresTerminees()
        assertEquals("14 kg × 10 ↓ …", etat.etatSuperset?.chaineDegressive(RoleSuperset.B))
        assertEquals("Curl", etat.etatSuperset?.nomVerrouille(RoleSuperset.B))
        assertEquals(listOf("Curl", "", ""), vm.valeurs(RoleSuperset.B))
        assertEquals(listOf("Élévations", "8", "15"), vm.valeurs(RoleSuperset.A))

        vm.saisirOnglet(RoleSuperset.B, poids = "10", repetitions = "8")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 }
        assertEquals("Série 1 enregistrée · A 8 kg × 15 · B 14 kg × 10 ↓ 10 kg × 8", dernierToast())
        assertEquals(2, dao.lireComplet(id)!!.exercices[1].series.single().paliers.size)
    }

    @Test
    fun `historique A ou B selon l'onglet actif`() = runTest {
        passe(LocalDate.of(2026, 10, 5), "Bras", "Curl marteau", 14.0 to 10)
        creer()
        val vm = ecran()
        backgroundScope.launch { vm.historiqueDisponible.collect {} }
        vm.enCours()
        vm.saisir(nom = "Élévations")
        vm.commencerSuperset()
        vm.enSuperset()
        assertFalse(vm.historiqueDisponible.value)
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, nom = "curl MARTEAU")
        vm.historiqueDisponible.attendre { it }

        vm.ouvrirHistorique()
        assertEquals("Curl marteau", vm.formulaire.attendre { it.historique != null }.historique?.nom)
        vm.fermerHistorique()
        vm.basculer(RoleSuperset.A)
        Snapshot.sendApplyNotifications()
        vm.historiqueDisponible.attendre { !it }
    }

    @Test
    fun `appli tuee au milieu d'un superset, l'etat est restaure`() = runTest {
        creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, "Curl", "12", "11")
        // Écran en arrière-plan, puis processus tué.
        vm.memoriserSaisie()
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset?.repetitionsB == "11" }
        vms.vider()

        val reprise = ecran(BrouillonSaisie())
        reprise.enSuperset()
        assertEquals(RoleSuperset.B, reprise.ongletActif)
        assertEquals(listOf("Élévations", "8", "15"), reprise.valeurs(RoleSuperset.A))
        assertEquals(listOf("Curl", "12", "11"), reprise.valeurs(RoleSuperset.B))
    }

    // --- RIR par palier (DECISIONS.md) ---

    private fun SaisieViewModel.rir(role: RoleSuperset = RoleSuperset.A) = champs(role).rir

    /** RIR de chaque palier, série par série, exercice par exercice. */
    private suspend fun rirs(id: Long) = dao.lireComplet(id)!!.exercices.map { e -> e.series.map { s -> s.paliers.map { it.rir } } }

    @Test
    fun `RIR enregistre avec son palier puis efface, un par palier de degressive, retabli par Annuler`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Tirage", poids = "45", repetitions = "10")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 }
        vm.ecrituresTerminees()
        assertEquals("Série 1 enregistrée · 45 kg × 10", dernierToast())

        vm.saisir(poids = "45", repetitions = "10")
        vm.appuyerRir(3)
        vm.appuyerRir(3)
        assertNull(vm.rir())
        vm.appuyerRir(2)
        assertEquals(Rir(2), vm.rir())
        vm.degressive()
        vm.paliersGardes(1)
        vm.ecrituresTerminees()
        // Chaque palier a son RIR : celui du palier suivant reste à choisir.
        assertNull(vm.rir())
        vm.saisir(poids = "30", repetitions = "8")
        // Plage : deux pastilles voisines.
        vm.appuyerRir(0)
        vm.appuyerRir(1)
        assertEquals(Rir(0, 1), vm.rir())
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 3 }
        vm.ecrituresTerminees()
        assertEquals("Série 2 enregistrée · 45 kg × 10 (RIR 2) ↓ 30 kg × 8 (RIR 0-1)", dernierToast())
        assertNull(vm.rir())
        assertEquals(listOf(listOf(listOf(null), listOf(Rir(2), Rir(0, 1)))), rirs(id))

        // Annuler remet le RIR du palier courant ; le palier gardé retrouve le sien.
        vm.annulerSerie()
        vm.paliersGardes(1)
        vm.ecrituresTerminees()
        assertEquals(Rir(0, 1), vm.rir())
        assertEquals(listOf(listOf(listOf(null))), rirs(id))
        assertEquals(listOf(ValeursPalier(45.0, 10, Rir(2))), dao.lireEnCoursComplet()?.paliersEnCours?.map { it.valeurs })
    }

    @Test
    fun `nouvel exercice et dialogue 4a gardent le RIR, passer sans rien enregistrer l'efface`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Squat", poids = "100", repetitions = "5")
        vm.appuyerRir(1)
        vm.enregistrer(Suite.NouvelExercice)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.entrainement?.nouvelExercice == true }
        vm.ecrituresTerminees()
        assertNull(vm.rir())

        vm.saisir(nom = "Fentes", repetitions = "10")
        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.nomVerrouille == "Fentes" }
        vm.ecrituresTerminees()
        // Champs vides et RIR choisi : rien à enregistrer, le RIR s'efface avec le passage.
        vm.appuyerRir(4)
        vm.enregistrer(Suite.NouvelExercice)
        assertTrue(vm.formulaire.value.passage is PassageExercice.Simple)
        vm.confirmerPassage()
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.entrainement?.nouvelExercice == true }
        vm.ecrituresTerminees()
        assertNull(vm.rir())

        vm.saisir(nom = "Mollets", repetitions = "20")
        vm.appuyerRir(5)
        vm.demanderFin()
        val dialogue = vm.formulaire.attendre { it.dialogue != null }.dialogue as DialogueFin.AvecSerie
        assertEquals("PDC × 20 (RIR 5+)", dialogue.serie.description)
        vm.terminer(avecSerie = true)
        vm.etat.attendre { it == EtatSaisie.Aucun }
        assertEquals(listOf(listOf(listOf(Rir(1))), listOf(listOf(null)), listOf(listOf(Rir(5)))), rirs(id))
    }

    @Test
    fun `superset, un RIR par onglet, memorise, restaure apres un kill, efface apres le tour et la degressive`() = runTest {
        val id = creer()
        val vm = ecran(attendreToast = toastsPermanents)
        vm.enCours()
        vm.saisir(nom = "Élévations", poids = "8", repetitions = "15")
        vm.commencerSuperset()
        vm.enSuperset()
        vm.basculer(RoleSuperset.B)
        vm.saisirOnglet(RoleSuperset.B, "Curl", "12", "11")
        vm.appuyerRir(1)
        vm.appuyerRir(2)
        assertEquals(Rir(1, 2), vm.rir(RoleSuperset.B))
        assertNull(vm.rir(RoleSuperset.A))
        // Mémorisé en base à chaque appui : l'appli peut être tuée.
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset?.rirB == Rir(1, 2) }
        vms.vider()

        val reprise = ecran(BrouillonSaisie(), attendreToast = toastsPermanents)
        reprise.enSuperset()
        assertEquals(RoleSuperset.B, reprise.ongletActif)
        assertEquals(Rir(1, 2), reprise.rir(RoleSuperset.B))
        assertNull(reprise.rir(RoleSuperset.A))

        reprise.enregistrer(Suite.NouvelleSerie)
        reprise.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 2 }
        reprise.ecrituresTerminees()
        assertEquals("Série 1 enregistrée · A 8 kg × 15 · B 12 kg × 11 (RIR 1-2)", dernierToast())
        assertNull(reprise.rir(RoleSuperset.B))
        assertEquals(null, dao.lireEnCoursComplet()?.superset?.rirB)

        // Dégressive sur A : le palier gardé emporte son RIR, l'onglet repart sans.
        reprise.saisirOnglet(RoleSuperset.A, poids = "6", repetitions = "12")
        reprise.appuyerRir(2)
        reprise.degressive()
        reprise.paliersGardes(1)
        reprise.ecrituresTerminees()
        assertNull(reprise.rir(RoleSuperset.A))
        reprise.saisirOnglet(RoleSuperset.A, poids = "4", repetitions = "10")
        reprise.appuyerRir(0)
        reprise.saisirOnglet(RoleSuperset.B, poids = "10", repetitions = "10")
        reprise.enregistrer(Suite.NouvelleSerie)
        reprise.etat.attendre { (it as? EtatSaisie.EnCours)?.numeroSerie == 3 }
        reprise.ecrituresTerminees()
        assertEquals("Série 2 enregistrée · A 6 kg × 12 (RIR 2) ↓ 4 kg × 10 (RIR 0) · B 10 kg × 10", dernierToast())
        assertEquals(listOf(listOf(listOf(null), listOf(Rir(2), Rir(0))), listOf(listOf(Rir(1, 2)), listOf(null))), rirs(id))
    }

    @Test
    fun `annuler un superset commence par erreur, A redevient l'exercice courant`() = runTest {
        val id = creer()
        val vm = ecran()
        vm.enCours()
        vm.saisir(nom = "Tirage", poids = "40", repetitions = "10")
        vm.appuyerRir(2)
        vm.commencerSuperset()
        assertTrue(vm.enSuperset().supersetAnnulable)
        vm.basculer(RoleSuperset.B)

        // B vide : pas de confirmation.
        vm.demanderAnnulationSuperset()
        assertTrue((vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset == null } as EtatSaisie.EnCours).supersetPossible)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (vm.ongletActif != RoleSuperset.A) delay(5) } }
        assertEquals(listOf("Tirage", "40", "10"), vm.valeurs(RoleSuperset.A))
        assertEquals(Rir(2), vm.champs(RoleSuperset.A).rir)
        // Une mémorisation tardive ne le rétablit pas.
        vm.memoriserSaisie()
        assertNull(dao.lireEnCoursComplet()!!.superset)

        vm.enregistrer(Suite.NouvelleSerie)
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.verrouille == true }
        assertNull(dao.lireComplet(id)!!.exercices.single().exercice.supersetId)
    }

    @Test
    fun `annuler un superset dont B est saisi demande confirmation`() = runTest {
        creer()
        val vm = ecran()
        vm.enCours()
        vm.commencerSuperset()
        vm.enSuperset()
        vm.saisirOnglet(RoleSuperset.B, nom = "Curl")

        vm.demanderAnnulationSuperset()
        assertTrue(vm.formulaire.value.annulationSuperset)
        vm.garderSuperset()
        assertEquals("Curl", vm.valeurs(RoleSuperset.B).first())
        assertTrue(vm.enCours().superset != null)

        vm.demanderAnnulationSuperset()
        vm.annulerSuperset()
        vm.etat.attendre { (it as? EtatSaisie.EnCours)?.superset == null }
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (vm.valeurs(RoleSuperset.B).first() != "") delay(5) } }
        assertFalse(vm.formulaire.value.annulationSuperset)
    }
}
