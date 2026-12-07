package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.feature.entry.ALL_QUICK_MODES
import com.estacionamiento.app.feature.entry.EntryModeSection
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import com.estacionamiento.domain.pricing.EntryMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Selector de modalidad del ingreso en un teléfono de 360 dp de ancho (328 dp útiles). */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class EntryLayoutTest {
    @get:Rule val rule = createComposeRule()

    private val summary = "General (versión 1): $900 cada 30 min"

    private fun show(mode: EntryMode = EntryMode.NORMAL, error: String? = null, onMode: (EntryMode) -> Unit = {}) = rule.setContent {
        EstacionamientoTheme {
            Column(Modifier.width(328.dp)) {
                EntryModeSection(mode, onMode, summary.takeIf { error == null }, error, moreOpen = false, onToggleMore = {}, options = ALL_QUICK_MODES)
            }
        }
    }

    private fun assertNoTextIsCut() {
        val hasLayout = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        rule.onAllNodes(hasLayout, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results.forEach {
                // Cortado = líneas que no caben, «…» o una línea más ancha que su caja
                // (con 2 px de tolerancia por el espaciado entre letras).
                val widest = (0 until it.lineCount).maxOfOrNull { l -> it.getLineRight(l) - it.getLineLeft(l) } ?: 0f
                val cut = it.didOverflowHeight ||
                    (0 until it.lineCount).any { l -> it.isLineEllipsized(l) } ||
                    widest - it.size.width > 2f
                assertFalse(
                    "Texto cortado: ${it.layoutInput.text} (caja ${it.size}, líneas ${it.lineCount}, línea más ancha ${(0 until it.lineCount).maxOfOrNull { l -> it.getLineRight(l) - it.getLineLeft(l) }}, alto ${it.didOverflowHeight}, máx. ${it.layoutInput.constraints})",
                    cut,
                )
            }
        }
    }

    private fun option(label: String) = rule.onNode(hasText(label) and isSelectable(), useUnmergedTree = false)

    @Test
    fun threeModesSummaryAndMoreOptions() {
        var picked by mutableStateOf<EntryMode?>(null)
        show(onMode = { picked = it })
        for (label in listOf("General", "Camión", "Ticket diario", "Más opciones de tarifa")) {
            rule.onNodeWithText(label).assertIsDisplayed()
        }
        rule.onNodeWithText("Se aplicará: $summary").assertIsDisplayed()
        option("General").assertIsSelected()
        option("Ticket diario").assertIsNotSelected()
        option("Ticket diario").performClick()
        assertEquals(EntryMode.DAILY, picked)
        assertNoTextIsCut()
    }

    @Test
    fun exclusiveLeavesNoQuickModeSelected() {
        show(mode = EntryMode.EXCLUSIVE)
        for (label in listOf("General", "Camión", "Ticket diario")) option(label).assertIsNotSelected()
    }

    @Test
    fun missingTariffShowsReasonInsteadOfSummary() {
        show(mode = EntryMode.DAILY, error = "no hay una tarifa marcada como «Ticket diario»")
        rule.onNodeWithText("No disponible", substring = true).assertIsDisplayed()
        rule.onAllNodes(hasText("Se aplicará", substring = true)).fetchSemanticsNodes().let { assertEquals(0, it.size) }
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largeTextIsNotCut() {
        show()
        assertNoTextIsCut()
        option("Ticket diario").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeTextWrapsInsteadOfCutting() {
        show()
        assertNoTextIsCut()
        option("Ticket diario").assertIsDisplayed()
    }
}
