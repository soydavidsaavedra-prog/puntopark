package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.feature.dashboard.HomeContent
import com.estacionamiento.app.feature.dashboard.HomeState
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Inicio en un teléfono de 360×640 dp. Al alto se le restan la barra de estado (24 dp),
 * la barra inferior de la app (80 dp) y la de navegación de Android (48 dp): quedan 488 dp.
 */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class HomeLayoutTest {
    @get:Rule val rule = createComposeRule()

    private val state = HomeState(
        parkingName = "NEGOCIO PRUEBA",
        operatorLabel = "Ana PRUEBA · Empleado",
        online = true,
        inside = "12",
        collected = "$123.456",
        shift = "Abierta",
        shiftLine = "Este turno: 30 entradas · 18 salidas.",
        notices = listOf(StatusKind.SYNC_PENDING to "Por enviar: 3", StatusKind.CLOSED to "Impresora: desconectada"),
        noTariffs = false,
    )

    private fun show() = rule.setContent {
        EstacionamientoTheme { Box(Modifier.size(360.dp, 488.dp)) { HomeContent(state, onNavigate = {}) } }
    }

    /** Ningún texto en pantalla queda cortado (con «…» o fuera de su caja). */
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

    @Test
    fun mainActionsFitWithoutScrolling() {
        show()
        for (label in listOf("Dentro", "Recaudado", "Caja", "Registrar ingreso", "Salida o ticket", "Vehículos", "Más opciones")) {
            rule.onNodeWithText(label).assertIsDisplayed()
        }
        val bottom = rule.onNodeWithText("Más opciones").getUnclippedBoundsInRoot().bottom
        assertTrue("Los accesos terminan en $bottom, fuera de los 488 dp visibles", bottom <= 488.dp)
        assertNoTextIsCut()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largeTextKeepsEverythingReadable() {
        show()
        assertNoTextIsCut()
        for (label in listOf("Registrar ingreso", "Más opciones", "Por enviar: 3", "Versión de PRUEBA.")) {
            rule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeTextScrollsInsteadOfCutting() {
        show()
        assertNoTextIsCut()
        for (label in listOf("$123.456", "Registrar ingreso", "Salida o ticket", "Más opciones", "Versión de PRUEBA.")) {
            rule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
    }
}
