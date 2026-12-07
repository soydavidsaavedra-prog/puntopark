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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.data.db.PaymentMethodEntity
import com.estacionamiento.app.feature.checkout.PaymentMethodSelector
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import com.estacionamiento.domain.model.PaymentMethodKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Métodos de pago del cobro como botones segmentados, en el ancho útil del diálogo
 * de un teléfono de 360 dp (unos 264 dp).
 */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class PaymentSelectorLayoutTest {
    @get:Rule val rule = createComposeRule()

    private fun method(id: Long, name: String, kind: PaymentMethodKind) =
        PaymentMethodEntity(id = id, name = name, active = true, sortOrder = id.toInt(), createdAt = 0, kind = kind)

    private val methods = listOf(
        method(1, "Efectivo", PaymentMethodKind.CASH),
        method(2, "Débito", PaymentMethodKind.ELECTRONIC),
        method(3, "Transferencia bancaria", PaymentMethodKind.ELECTRONIC),
        method(4, "Vale empresa", PaymentMethodKind.UNSPECIFIED),
    )
    private val labels = listOf("Efectivo", "Débito", "Transferencia bancaria", "Vale empresa (sin clasificar)")

    private var selected by mutableStateOf<Long?>(null)

    private fun show() = rule.setContent {
        EstacionamientoTheme {
            Column(Modifier.width(264.dp)) { PaymentMethodSelector(methods, selected) { selected = it } }
        }
    }

    private fun option(label: String) = rule.onNode(hasText(label) and isSelectable())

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
                    "Texto cortado: ${it.layoutInput.text} (caja ${it.size}, líneas ${it.lineCount}, línea más ancha $widest, alto ${it.didOverflowHeight}, máx. ${it.layoutInput.constraints})",
                    cut,
                )
            }
        }
    }

    private fun assertEveryOptionIsWholeAndTouchable() {
        for (label in labels) {
            val b = option(label).getUnclippedBoundsInRoot()
            assertTrue("«$label» mide ${b.bottom - b.top} de alto", b.bottom - b.top >= 48.dp)
            assertTrue("«$label» se sale por la derecha (${b.right})", b.right <= 264.dp)
        }
    }

    @Test
    fun nothingIsChosenUntilTheOperatorTapsAMethod() {
        show()
        for (label in labels) option(label).assertIsNotSelected()
        assertNull(selected)
        option("Débito").performClick()
        assertEquals(2L, selected)
        option("Débito").assertIsSelected()
        for (label in labels - "Débito") option(label).assertIsNotSelected()
        option("Vale empresa (sin clasificar)").performClick()
        assertEquals(4L, selected)
        option("Débito").assertIsNotSelected()
    }

    @Test
    fun chargeStaysDisabledUntilAMethodIsChosen() {
        rule.setContent {
            EstacionamientoTheme {
                ConfirmDialog(
                    title = "Confirmar cobro y salida", text = "PRUEBA", confirmLabel = "Cobrar \$900",
                    confirmEnabled = selected != null, onConfirm = {}, onDismiss = {},
                    extraContent = { PaymentMethodSelector(methods, selected) { selected = it } },
                )
            }
        }
        rule.onNodeWithText("Cobrar \$900").assertIsNotEnabled()
        option("Efectivo").performClick()
        rule.onNodeWithText("Cobrar \$900").assertIsEnabled()
        assertEquals(1L, selected)
    }

    @Test
    fun normalText() { show(); assertNoTextIsCut(); assertEveryOptionIsWholeAndTouchable() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largeText() { show(); assertNoTextIsCut(); assertEveryOptionIsWholeAndTouchable() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeText() { show(); assertNoTextIsCut(); assertEveryOptionIsWholeAndTouchable() }
}
