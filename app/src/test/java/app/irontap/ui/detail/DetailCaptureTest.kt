package app.irontap.ui.detail

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import app.irontap.donnees.Entrainement
import app.irontap.donnees.EntrainementComplet
import app.irontap.donnees.Exercice
import app.irontap.donnees.ExerciceAvecSeries
import app.irontap.donnees.SerieAvecPaliers
import app.irontap.donnees.ValeursPalier
import app.irontap.donnees.RoleSuperset
import app.irontap.donnees.Rir
import app.irontap.donnees.serieDeTest
import app.irontap.logique.Suggestion
import app.irontap.ui.verifierAjoutsPoids
import app.irontap.ui.theme.IronTapTheme
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDate

/** Captures du détail (maquettes 6a, 6b, 6c) et de l'édition de série (7), à comparer avec la planche. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h750dp-xxhdpi")
@OptIn(ExperimentalRoborazziApi::class)
class DetailCaptureTest {

    @get:Rule
    val compose = createComposeRule()

    private val t0 = Instant.parse("2026-10-12T17:00:00Z")
    private var idSerie = 0L

    /** Exercice et ses séries ; une série dégressive est une liste de plusieurs paliers. */
    private fun exercice(id: Long, nom: String, vararg series: List<Pair<Double?, Int>>) = ExerciceAvecSeries(
        Exercice(id, 1, nom, id.toInt()),
        series.mapIndexed { i, paliers ->
            serieDeTest(++idSerie, id, i + 1, paliers[0].first, paliers[0].second, t0, *paliers.drop(1).toTypedArray())
        },
    )

    private fun s(poids: Double?, reps: Int) = listOf(poids to reps)

    private val complet = EntrainementComplet(
        Entrainement(1, LocalDate.of(2026, 10, 12), "Dos / biceps", t0, termineLe = t0),
        listOf(
            // Série 3 dégressive, comme la maquette 6a.
            exercice(1, "Tirage vertical", s(40.0, 15), s(45.0, 12), listOf(45.0 to 10, 30.0 to 8, 20.0 to 6)),
            exercice(2, "Curl haltères", s(12.0, 12), s(14.0, 10), s(14.0, 8)),
            exercice(3, "Tirage horizontal", s(50.0, 12), s(55.0, 10)),
        ),
    )
    private val tirage = complet.exercices[0]

    private object SansNavigation : NavigationDetail {
        override fun retour() = Unit
        override fun modifierEntrainement() = Unit
        override fun ouvrirSaisie() = Unit
    }

    private open class SansAction : ActionsDetail {
        override fun modifierSerie(exercice: Exercice, serie: SerieAvecPaliers) = Unit
        override fun ajouterSerie(exercice: Exercice) = Unit
        override fun supprimerSerie(exercice: Exercice, serie: SerieAvecPaliers) = Unit
        override fun renommer(exercice: Exercice) = Unit
        override fun ajouterSerieAuTour(exercice: Exercice, tour: Int) = Unit
        override fun ajouterTour(bloc: BlocDetail.Superset) = Unit
        override fun modifierTour(bloc: BlocDetail.Superset, tour: TourSuperset) = Unit
        override fun supprimerTour(bloc: BlocDetail.Superset, tour: TourSuperset) = Unit
    }

    private object SansEdition : ActionsEdition {
        override fun ajouterAuPoids(valeur: Int) = Unit
        override fun ajouterAuxRepetitions(valeur: Int) = Unit
        override fun appuyerRir(valeur: Int) = Unit
        override fun ajouterPalier() = 0L
        override fun retirerPalier(cle: Long) = Unit
        override fun enregistrer() = Unit
        override fun supprimer(exercice: Exercice, serie: SerieAvecPaliers) = Unit
        override fun fermer() = Unit
    }

    private fun afficher(
        serieRevelee: Long? = null,
        menuOuvert: Boolean = false,
        actions: ActionsDetail = SansAction(),
        pardessus: @androidx.compose.runtime.Composable () -> Unit = {},
    ) = compose.setContent {
        IronTapTheme {
            ContenuDetail(complet, serieRevelee, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, actions, menuOuvert)
            pardessus()
        }
    }

    @Test
    fun parDefaut() {
        afficher()
        // Série 3 dégressive : paliers empilés sous la valeur principale, précédés d'une flèche.
        compose.onNode(hasText("45 kg × 10")).assertIsDisplayed()
        compose.onNode(hasText("30 kg × 8")).assertIsDisplayed()
        compose.onNode(hasText("20 kg × 6")).assertIsDisplayed()
        compose.onAllNodes(hasContentDescription("puis"), useUnmergedTree = true).assertCountEquals(2)
        compose.onRoot().captureRoboImage()
    }

    @Test
    fun serieBalayee() {
        val serie = tirage.series[1]
        afficher(serieRevelee = serie.serie.id) {
            DialogueSuppressionSerie(SuppressionSerie(tirage.exercice, serie), nombreSeries = 3, erreur = false, onAnnuler = {}, onSupprimer = {})
        }
        compose.waitForIdle()
        captureScreenRoboImage()
    }

    @Test
    fun menu() {
        afficher(menuOuvert = true)
        compose.waitForIdle()
        captureScreenRoboImage()
    }

    @Test
    fun editionSerie() {
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, tirage.series[1]),
                paliers = listOf(ChampsPalier(0, "45", "12")),
                paliersEnErreur = emptySet(),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.waitForIdle()
        compose.verifierAjoutsPoids(listOf("+1", "+2", "+5", "+10", "+20"), largeur = 360f)
        captureScreenRoboImage()
    }

    @Test
    fun renommage() {
        afficher {
            DialogueRenommage(
                nom = TextFieldState("Tir"),
                erreur = false,
                erreurEnregistrement = false,
                suggestions = listOf(Suggestion("Tirage vertical", 0, 3), Suggestion("Tirage horizontal", 0, 3)),
                onChoisir = {},
                onAnnuler = {},
                onEnregistrer = {},
            )
        }
        compose.waitForIdle()
        captureScreenRoboImage()
    }

    @Test
    fun suppressionEntrainement() {
        afficher {
            DialogueSuppressionEntrainement(complet.entrainement, erreur = false, onAnnuler = {}, onSupprimer = {})
        }
        compose.waitForIdle()
        captureScreenRoboImage()
    }

    @Test
    fun `balayer une serie vers la gauche demande sa suppression`() {
        val demandes = mutableListOf<SerieAvecPaliers>()
        afficher(
            actions = object : SansAction() {
                override fun supprimerSerie(exercice: Exercice, serie: SerieAvecPaliers) {
                    demandes += serie
                }
            },
        )
        compose.onNode(hasClickAction() and hasText("45 kg × 12")).performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(listOf(tirage.series[1]), demandes)
    }

    /** 7·D : tableau des paliers d'une dégressive, palier 2 en cours de modification. */
    @Test
    fun editionDegressive() {
        val serie = tirage.series[2]
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, serie, tableau = true),
                // « 102,25 » : un poids de 6 caractères élargit son champ au lieu d'être coupé.
                paliers = listOf(ChampsPalier(0, "45", "10"), ChampsPalier(1, "30", "8"), ChampsPalier(2, "102,25", "6")),
                paliersEnErreur = emptySet(),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.onNode(hasContentDescription("Poids du palier 2")).requestFocus()
        compose.waitForIdle()
        // Le palier 1 ne se retire pas : un seul ✕ par palier dégressif.
        compose.onAllNodes(hasContentDescription("Retirer ce palier")).assertCountEquals(2)
        compose.onNode(hasContentDescription("Poids du palier 1")).assertWidthIsEqualTo(92.dp)
        val large = compose.onNode(hasContentDescription("Poids du palier 3")).fetchSemanticsNode().size.width
        assertTrue(large > compose.onNode(hasContentDescription("Poids du palier 1")).fetchSemanticsNode().size.width)
        captureScreenRoboImage()
    }

    // --- Superset (H, 3·S+ T1) ---

    private val epaules = EntrainementComplet(
        Entrainement(2, LocalDate.of(2026, 10, 15), "Épaules / bras", t0, termineLe = t0),
        listOf(
            exercice(10, "Développé militaire", s(30.0, 10), s(32.5, 8)),
            exercice(11, "Élévations latérales", s(8.0, 15), s(8.0, 12), s(6.0, 12), s(6.0, 10)).let {
                it.copy(exercice = it.exercice.copy(supersetId = "s1", supersetRole = RoleSuperset.A))
            },
            exercice(12, "Curl marteau", s(12.0, 12), s(12.0, 10), s(10.0, 10)).let {
                it.copy(exercice = it.exercice.copy(supersetId = "s1", supersetRole = RoleSuperset.B))
            },
        ),
    )

    /** H : A et B dans une carte, une ligne par tour, « — » pour la série manquante du tour 4. */
    @Test
    fun superset() {
        compose.setContent {
            IronTapTheme { ContenuDetail(epaules, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction()) }
        }
        compose.onNode(hasText("—")).assertIsDisplayed()
        compose.onNode(hasText("Ajouter un tour")).assertIsDisplayed()
        compose.onRoot().captureRoboImage()
    }

    /** T1 : « Ajouter un tour », A et B dans la même feuille, valeurs du tour précédent en indication. */
    @Test
    fun ajoutTour() {
        val a = epaules.exercices[1].exercice
        val b = epaules.exercices[2].exercice
        val champs = mapOf(RoleSuperset.A to ChampsPalier(-1, "6"), RoleSuperset.B to ChampsPalier(-2))
        compose.setContent {
            IronTapTheme {
                ContenuDetail(epaules, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction())
                FeuilleTour(
                    edition = EditionTour(
                        a, b, tour = 5, existant = false, series = emptyMap(),
                        indications = mapOf(RoleSuperset.A to ValeursPalier(6.0, 10), RoleSuperset.B to ValeursPalier(10.0, 10)),
                        precedent = 4,
                    ),
                    champs = champs,
                    paliersEnErreur = emptySet(),
                    erreurEnregistrement = false,
                    enregistrable = true,
                    onEnregistrer = {},
                    onSupprimer = {},
                    onFermer = {},
                )
            }
        }
        compose.onNode(hasContentDescription("Poids de l’exercice A")).requestFocus()
        compose.waitForIdle()
        compose.onNode(hasText("Valeurs du tour 4 en indication. Laisse B vide pour ajouter A seul.")).assertIsDisplayed()
        captureScreenRoboImage()
    }

    // --- RIR (DECISIONS.md) ---

    /** [complet] où les paliers des séries de [rirs] (identifiant → RIR de chaque palier, le principal d'abord) ont ces RIR. */
    private fun noter(complet: EntrainementComplet, rirs: Map<Long, List<Rir?>>) = complet.copy(
        exercices = complet.exercices.map { e ->
            e.copy(
                series = e.series.map { serie ->
                    val valeurs = rirs[serie.serie.id] ?: return@map serie
                    serie.copy(paliers = serie.paliers.mapIndexed { index, palier -> palier.copy(rirBas = valeurs.getOrNull(index)?.bas, rirHaut = valeurs.getOrNull(index)?.hautEnBase) })
                },
            )
        },
    )

    /** Badge « RIR » après chaque palier qui en a un, dégressive comprise. */
    @Test
    fun rir() {
        val note = noter(complet, mapOf(tirage.series[1].serie.id to listOf(Rir(2, 3)), tirage.series[2].serie.id to listOf(Rir(1), Rir(0), Rir(5))))
        compose.setContent {
            IronTapTheme { ContenuDetail(note, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction()) }
        }
        listOf("RIR 2-3", "RIR 1", "RIR 0", "RIR 5+").forEach { compose.onAllNodes(hasText(it), useUnmergedTree = true).assertCountEquals(1) }
        compose.onRoot().captureRoboImage()
    }

    /** Cases étroites d'un tour : la valeur passe à la ligne plutôt que de chasser le badge. */
    @Test
    fun rirSuperset() {
        val note = noter(epaules, mapOf(epaules.exercices[1].series[2].serie.id to listOf(Rir(2, 3)), epaules.exercices[2].series[1].serie.id to listOf(Rir(4, 5), Rir(0))))
        compose.setContent {
            IronTapTheme { ContenuDetail(note, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction()) }
        }
        compose.onAllNodes(hasText("RIR 2-3"), useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasText("RIR 4-5+"), useUnmergedTree = true).assertCountEquals(1)
        compose.onRoot().captureRoboImage()
    }

    /** Écran 7 : pastilles du RIR sous les boutons des répétitions, RIR de la série choisi. */
    @Test
    fun editionSerieRir() {
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, tirage.series[1]),
                paliers = listOf(ChampsPalier(0, "45", "12", "2")),
                paliersEnErreur = emptySet(),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("RIR 2")).assertIsOn().assertHeightIsEqualTo(48.dp)
        compose.onNode(hasContentDescription("RIR 0")).assertIsOff()
        captureScreenRoboImage()
    }

    /** Écran 7 : plage de RIR de la série, deux pastilles d'une seule forme. */
    @Test
    fun editionSerieRirPlage() {
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, tirage.series[1]),
                paliers = listOf(ChampsPalier(0, "45", "12", "1-2")),
                paliersEnErreur = emptySet(),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.waitForIdle()
        listOf("RIR 1", "RIR 2").forEach { compose.onNode(hasContentDescription(it)).assertIsOn() }
        compose.onNode(hasContentDescription("RIR 3")).assertIsOff()
        captureScreenRoboImage()
    }

    /** 7·D : un RIR au bout de chaque ligne, « 5 » affiché « 5+ », « RIR » tant qu'il est vide ; le ✕ tient sur 360 dp. */
    @Test
    fun editionDegressiveRir() {
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, tirage.series[2], tableau = true),
                paliers = listOf(ChampsPalier(0, "45", "10", "2"), ChampsPalier(1, "30", "8"), ChampsPalier(2, "20", "6", "5")),
                paliersEnErreur = emptySet(),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.waitForIdle()
        (1..3).forEach { compose.onNode(hasContentDescription("RIR du palier $it")).assertIsDisplayed() }
        compose.onAllNodes(hasContentDescription("Retirer ce palier")).assertCountEquals(2)
        compose.onAllNodes(hasContentDescription("Retirer ce palier")).fetchSemanticsNodes().forEach { noeud ->
            assertEquals(48f, with(compose.density) { noeud.size.width.toDp().value }, 0.5f)
        }
        captureScreenRoboImage()
    }

    /** 7·D : plages « 2-3 » et « 4-5+ » tapées, et « 1-3 » refusé avec son message. */
    @Test
    fun editionDegressiveRirPlage() {
        afficher {
            FeuilleEdition(
                edition = EditionSerie(tirage.exercice, tirage.series[2], tableau = true),
                paliers = listOf(ChampsPalier(0, "45", "10", "2-3"), ChampsPalier(1, "30", "8", "1-3"), ChampsPalier(2, "20", "6", "4-5")),
                paliersEnErreur = emptySet(),
                rirsEnErreur = setOf(1),
                erreurEnregistrement = false,
                actions = SansEdition,
            )
        }
        compose.waitForIdle()
        compose.onNode(hasText("RIR : un nombre, ou deux qui se suivent (2-3)")).assertIsDisplayed()
        compose.onAllNodes(hasContentDescription("Retirer ce palier")).assertCountEquals(2)
        captureScreenRoboImage()
    }

    /** Feuille d'un tour : RIR à droite des répétitions de A et de B, « RIR » tant qu'il est vide. */
    @Test
    fun tourRir() {
        val a = epaules.exercices[1].exercice
        val b = epaules.exercices[2].exercice
        compose.setContent {
            IronTapTheme {
                ContenuDetail(epaules, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction())
                FeuilleTour(
                    edition = EditionTour(a, b, tour = 2, existant = true, series = emptyMap()),
                    champs = mapOf(RoleSuperset.A to ChampsPalier(-1, "8", "12", "1-2"), RoleSuperset.B to ChampsPalier(-2, "12", "10")),
                    paliersEnErreur = emptySet(),
                    erreurEnregistrement = false,
                    enregistrable = true,
                    onEnregistrer = {},
                    onSupprimer = {},
                    onFermer = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("RIR de l’exercice A")).assertIsDisplayed()
        compose.onNode(hasContentDescription("RIR de l’exercice B")).assertIsDisplayed()
        captureScreenRoboImage()
    }

    /** « Reprendre l'entraînement » en bas de la liste, avec l'erreur d'une reprise impossible. */
    @Test
    fun reprendre() {
        var appuis = 0
        compose.setContent {
            IronTapTheme {
                ContenuDetail(
                    complet, null, SansNavigation, onExporter = {}, onSupprimerEntrainement = {}, SansAction(),
                    onReprendre = { appuis++ }, erreurReprise = true,
                )
            }
        }
        val bouton = hasClickAction() and hasText("Reprendre l’entraînement")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(bouton)
        compose.onNode(bouton).performClick()
        assertEquals(1, appuis)
        compose.onRoot().captureRoboImage()
    }
}
