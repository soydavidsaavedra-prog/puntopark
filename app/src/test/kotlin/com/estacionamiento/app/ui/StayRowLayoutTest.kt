package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.components.StayRow
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import com.estacionamiento.app.ui.theme.AppIcons
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Fila de vehículo activo (lista y búsqueda de salida) en 360 dp de ancho: 328 dp útiles. */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class StayRowLayoutTest {
    @get:Rule val rule = createComposeRule()

    private fun show() = rule.setContent {
        EstacionamientoTheme {
            Column(Modifier.width(328.dp)) {
                StayRow(
                    plate = "ABCD12",
                    elapsed = "25 h 3 min · entrada 22/10/2026 14:05",
                    amount = "Más de 24 h",
                    onClick = {},
                    modeIcon = AppIcons.Calendar,
                    modeLabel = "Ticket diario PRUEBA",
                ) {
                    Text("ABCD-2345")
                    StatusChip(StatusKind.PENDING, "Impresión pendiente")
                    StatusChip(StatusKind.INFO, "Turno anterior")
                }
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

    private fun assertBadgesInsideRow() {
        for (label in listOf("ABCD-2345", "Impresión pendiente", "Turno anterior", "Más de 24 h")) {
            val bounds = rule.onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("«$label» se sale por la derecha (${bounds.right})", bounds.right <= 328.dp)
        }
    }

    @Test
    fun normalText() { show(); assertNoTextIsCut(); assertBadgesInsideRow() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largeText() { show(); assertNoTextIsCut(); assertBadgesInsideRow() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeText() { show(); assertNoTextIsCut(); assertBadgesInsideRow() }
}
