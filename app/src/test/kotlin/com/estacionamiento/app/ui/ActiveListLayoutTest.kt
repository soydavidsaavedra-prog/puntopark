package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.ActiveStay
import com.estacionamiento.app.feature.active.ActiveFilter
import com.estacionamiento.app.feature.active.ALL_ACTIVE_FILTERS
import com.estacionamiento.app.feature.active.ActiveListContent
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** «Vehículos activos» con los filtros por modalidad en 360×640 dp: 328 dp útiles de ancho. */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class ActiveListLayoutTest {
    @get:Rule val rule = createComposeRule()

    private val entryAt = 1_700_000_000_000L
    private val now = entryAt + 45 * 60_000

    private fun stay(id: Long, plate: String, code: String, tariff: TariffParams) = ActiveStay(
        StayEntity(
            id = id, publicCode = code, plate = plate, plateRaw = plate, entryAt = entryAt, exitAt = null,
            type = StayType.NORMAL, status = StayStatus.ACTIVE, tariffId = id, tariffVersion = 1,
            tariffSnapshot = TariffSnapshotCodec.encode(tariff), agreementId = null, agreementSnapshot = null,
            specialTicketId = null, totalMinor = null, paidMinor = 0, balanceMinor = null, chargeBreakdown = null,
            notes = null, printStatus = PrintStatus.PENDING, createdAt = entryAt, updatedAt = entryAt,
        ),
        fromEarlierShift = id == 3L,
    )

    private val stays = listOf(
        stay(1, "GENE11", "AAAAAAAA", ConfirmedDefaults.GENERAL),
        stay(2, "CAMI11", "BBBBBBBB", ConfirmedDefaults.TRUCK),
        stay(3, "DIAR11", "CCCCCCCC", ConfirmedDefaults.DAILY),
    )

    private var filter by mutableStateOf(ActiveFilter.ALL)
    private var query by mutableStateOf("")
    private val opened = mutableListOf<Long>()

    private fun show() = rule.setContent {
        EstacionamientoTheme {
            Column(Modifier.size(328.dp, 488.dp).verticalScroll(rememberScrollState())) {
                ActiveListContent(stays, now, CurrencySpec("CLP", 0), query, { query = it }, filter, { filter = it }, { opened += it }, ALL_ACTIVE_FILTERS)
            }
        }
    }

    private fun option(label: String) = rule.onNode(hasText(label) and isSelectable())

    private fun visiblePlates() = listOf("GENE11", "CAMI11", "DIAR11").filter {
        rule.onAllNodes(hasText(it), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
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
                    "Texto cortado: ${it.layoutInput.text} (caja ${it.size}, líneas ${it.lineCount}, línea más ancha $widest, alto ${it.didOverflowHeight}, máx. ${it.layoutInput.constraints})",
                    cut,
                )
            }
        }
    }

    @Test
    fun filtersUpdateTheListInPlace() {
        show()
        option("Todos").assertIsSelected()
        assertEquals(listOf("GENE11", "CAMI11", "DIAR11"), visiblePlates())
        rule.onNodeWithText("3 de 3 vehículo(s) dentro").assertIsDisplayed()

        option("Camión").performClick()
        option("Camión").assertIsSelected()
        option("Todos").assertIsNotSelected()
        assertEquals(listOf("CAMI11"), visiblePlates())
        rule.onNodeWithText("1 de 3 vehículo(s) dentro").assertIsDisplayed()

        option("Ticket diario").performClick()
        assertEquals(listOf("DIAR11"), visiblePlates())

        option("Todos").performClick()
        assertEquals(listOf("GENE11", "CAMI11", "DIAR11"), visiblePlates())
    }

    @Test
    fun searchCombinesWithTheFilter() {
        show()
        option("Ticket diario").performClick()
        query = "CAMI"
        rule.waitForIdle()
        assertEquals(emptyList<String>(), visiblePlates())
        rule.onNodeWithText("Ningún vehículo dentro coincide con el filtro.").assertIsDisplayed()
        option("Todos").performClick()
        assertEquals(listOf("CAMI11"), visiblePlates())
    }

    @Test
    fun aFilteredRowStillOpensItsStay() {
        show()
        option("Ticket diario").performClick()
        rule.onNodeWithText("DIAR11").performScrollTo().performClick()
        assertEquals(listOf(3L), opened)
    }

    @Test
    fun normalTextIsNotCut() { show(); assertNoTextIsCut() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largeTextIsNotCut() { show(); assertNoTextIsCut(); option("Ticket diario").performScrollTo().assertIsDisplayed() }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeTextWrapsInsteadOfCutting() {
        show()
        assertNoTextIsCut()
        option("Ticket diario").performScrollTo().performClick()
        assertEquals(listOf("DIAR11"), visiblePlates())
        assertNoTextIsCut()
    }
}
