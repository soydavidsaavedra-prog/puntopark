package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.OpenShiftRef
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.MovementLine
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.cash.VoidLine
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Flujo obligatorio (sesión → caja → operar → cierre), permisos y cuadratura del cierre. */
class OperatingFlowTest {
    private val owner = Operator.Member("a0000000-0000-4000-8000-000000000001", "Dueño PRUEBA", StaffRole.OWNER)
    private val supervisor = Operator.Member("a0000000-0000-4000-8000-000000000002", "Supervisora PRUEBA", StaffRole.SUPERVISOR)
    private val employee = Operator.Member("a0000000-0000-4000-8000-000000000003", "Empleado PRUEBA", StaffRole.EMPLOYEE)
    private val other = Operator.Member("a0000000-0000-4000-8000-000000000004", "Otro PRUEBA", StaffRole.EMPLOYEE)
    private fun shiftOf(m: Operator.Member) = OpenShiftRef("s-${m.userId}", m.userId, m.displayName)

    private val financial = listOf(Permission.REGISTER_ENTRY, Permission.CHECKOUT, Permission.OPERATE_SHIFT)

    @Test
    fun withoutSessionNothingOperatesAndWithoutShiftNothingFinancial() {
        // Pruebas 3, 4 y 5.
        listOf(Operator.Unlinked, Operator.Anonymous).forEach { op ->
            financial.forEach { assertEquals(AccessPolicy.SIGN_IN_REQUIRED, OperatingRules.denial(op, it, shiftOf(employee))) }
            assertNotNull(OperatingRules.openDenial(op, null))
        }
        (financial + Permission.VOID_PAYMENT + Permission.VOID_STAY).forEach {
            assertEquals(OperatingRules.NO_SHIFT, OperatingRules.denial(owner, it, null))
        }
        financial.forEach { assertEquals(OperatingRules.NO_SHIFT, OperatingRules.denial(employee, it, null)) }
        assertNull(OperatingRules.openDenial(employee, null))
    }

    @Test
    fun anOpenShiftContinuesAndNoSecondOneIsOpened() {
        // Prueba 6: con su turno abierto, opera; no puede abrir otro.
        financial.forEach { assertNull(OperatingRules.denial(employee, it, shiftOf(employee))) }
        assertNotNull(OperatingRules.openDenial(employee, shiftOf(employee)))
        assertNotNull(ShiftCalculator.openError(Money.ZERO, alreadyOpen = true))
        assertNotNull(ShiftCalculator.openError(Money(-1), alreadyOpen = false))
    }

    @Test
    fun onlyTheOpenerOperatesTheShiftButSupervisorsCanVoidAndClose() {
        // Prueba 7: un empleado no opera la caja de otra persona ni hace acciones de supervisora.
        financial.forEach { assertTrue(OperatingRules.denial(employee, it, shiftOf(other))!!.contains("Otro PRUEBA")) }
        assertNotNull(OperatingRules.denial(employee, Permission.VOID_PAYMENT, shiftOf(employee)))
        assertNotNull(OperatingRules.denial(employee, Permission.CORRECT_PLATE, shiftOf(other)))
        assertNotNull(OperatingRules.closeDenial(employee, shiftOf(other)))
        // El empleado tampoco cierra su propia caja: el arqueo es de supervisora o dueño.
        assertEquals(AccessPolicy.CLOSE_BY_SUPERVISOR, OperatingRules.closeDenial(employee, shiftOf(employee)))
        // Prueba 8: la supervisora anula y cierra en el turno de un empleado, pero no cobra en él.
        assertNull(OperatingRules.denial(supervisor, Permission.VOID_PAYMENT, shiftOf(employee)))
        assertNull(OperatingRules.closeDenial(supervisor, shiftOf(employee)))
        assertNull(OperatingRules.closeDenial(supervisor, shiftOf(supervisor)))
        assertNull(OperatingRules.closeDenial(owner, shiftOf(employee)))
        assertNotNull(OperatingRules.denial(supervisor, Permission.CHECKOUT, shiftOf(employee)))
        assertNotNull(OperatingRules.denial(supervisor, Permission.EDIT_CONFIG, shiftOf(supervisor)))
        assertNull(OperatingRules.denial(owner, Permission.VOID_STAY, shiftOf(employee)))
        // Historial de cierres: el empleado solo ve los suyos.
        assertTrue(OperatingRules.canViewClose(employee, employee.userId))
        assertFalse(OperatingRules.canViewClose(employee, other.userId))
        assertTrue(OperatingRules.canViewClose(supervisor, other.userId))
        assertFalse(OperatingRules.canViewClose(Operator.Unlinked, null))
        // Un turno antiguo sin dueño registrado: nadie lo opera; supervisora o dueño lo cierran.
        val legacy = OpenShiftRef("legado", null, null)
        assertNotNull(OperatingRules.denial(owner, Permission.CHECKOUT, legacy))
        assertNull(OperatingRules.closeDenial(owner, legacy))
        assertNotNull(OperatingRules.closeDenial(employee, legacy))
    }

    // ───────────── Cuadratura ─────────────

    private val payments = listOf(
        ShiftPayment(Money(5_000), "Efectivo", PaymentMethodKind.CASH, voided = false),
        ShiftPayment(Money(3_000), "Débito", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(4_000), "Crédito", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(2_500), "Transferencia", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(1_000), "Efectivo", PaymentMethodKind.CASH, voided = false),
        ShiftPayment(Money(7_000), "Efectivo", PaymentMethodKind.CASH, voided = true),
    )
    private val moves = listOf(CashMove(CashMovementType.DEPOSIT, Money(2_000)), CashMove(CashMovementType.WITHDRAWAL, Money(1_500)))
    private val summary = ShiftCalculator.summarize(Money(10_000), payments, moves)

    private fun report(counted: Long = 16_000, note: String? = null) = ShiftCloseReport.build(
        businessName = "NEGOCIO PRUEBA", currency = CurrencySpec.CLP, shiftUuid = "0f1e2d3c-0000-4000-8000-000000000001",
        openedAt = 1_700_000_000_000, closedAt = 1_700_030_000_000, openedByName = "Empleado PRUEBA", closedByName = "Empleado PRUEBA",
        summary = summary, payments = payments,
        movements = listOf(
            MovementLine(1_700_001_000_000, CashMovementType.DEPOSIT, 2_000, "Sencillo"),
            MovementLine(1_700_002_000_000, CashMovementType.WITHDRAWAL, 1_500, "Compra | insumos"),
        ),
        voids = listOf(VoidLine(1_700_003_000_000, "Efectivo", 7_000, "Cobro duplicado")),
        agreementExits = 1, ticketExits = 2, countedCash = Money(counted), note = note,
        methodOrder = listOf("Efectivo", "Débito", "Crédito", "Transferencia"),
    )

    @Test
    fun expectedCashCountsTheFloatButCollectionsDoNot() {
        // Prueba 10: fondo 10.000 + efectivo 6.000 + ingreso 2.000 − retiro 1.500 = 16.500.
        assertEquals(Money(16_500), summary.expectedCash)
        val r = report()
        assertEquals(15_500L, r.totalCollectedMinor) // 6.000 + 3.000 + 4.000 + 2.500: sin el fondo
        assertEquals(listOf("Efectivo", "Débito", "Crédito", "Transferencia"), r.methods.map { it.name })
        assertEquals(6_000L, r.methods.first().amountMinor)
        assertEquals(2, r.methods.first().count)
    }

    @Test
    fun electronicPaymentsAreNotPhysicalCash() {
        // Prueba 11.
        assertEquals(Money(6_000), summary.cashSales)
        assertEquals(Money(9_500), summary.electronicSales)
        val onlyCard = ShiftCalculator.summarize(Money(1_000), listOf(ShiftPayment(Money(9_000), "Débito", PaymentMethodKind.ELECTRONIC, false)), emptyList())
        assertEquals(Money(1_000), onlyCard.expectedCash)
    }

    @Test
    fun cashMovementsChangeTheExpectedBalance() {
        // Prueba 12.
        val without = ShiftCalculator.summarize(Money(10_000), payments, emptyList())
        assertEquals(Money(16_000), without.expectedCash)
        assertEquals(Money(16_500), summary.expectedCash)
        val adjusted = ShiftCalculator.summarize(Money(10_000), payments, moves + CashMove(CashMovementType.ADJUSTMENT, Money(-300)))
        assertEquals(Money(16_200), adjusted.expectedCash)
    }

    @Test
    fun voidedPaymentsAreShownOnceAndNeverCounted() {
        // Prueba 13: el pago anulado de 7.000 no está en lo recaudado ni en el efectivo, y aparece una vez.
        assertEquals(1, summary.voidedCount)
        assertEquals(Money(7_000), summary.voidedAmount)
        val r = report()
        assertEquals(7_000L, r.voidedAmountMinor)
        assertFalse(r.methods.any { it.amountMinor >= 7_000 && it.name == "Efectivo" && it.count == 3 })
        assertEquals(15_500L, r.totalCollectedMinor)
    }

    @Test
    fun countAndDifferenceAreKeptAndNeedAnExplanation() {
        // Prueba 14: contado 16.000 frente a 16.500 esperado = −500; exige nota.
        assertNotNull(ShiftCalculator.closeError(summary, Money(16_000), null))
        assertNull(ShiftCalculator.closeError(summary, Money(16_000), "Faltan monedas"))
        val r = report(counted = 16_000, note = "Faltan monedas")
        assertEquals(16_500L, r.expectedCashMinor)
        assertEquals(16_000L, r.countedCashMinor)
        assertEquals(-500L, r.differenceMinor)
        assertEquals("Faltan monedas", r.note)
    }

    @Test
    fun aStoredReportKeepsItsOriginalValues() {
        // Prueba 17: lo que se guarda al cerrar se lee igual, aunque cambie todo lo demás.
        val r = report(counted = 16_600, note = "Sobra | con símbolos\ny salto")
        val decoded = ShiftReportCodec.decode(ShiftReportCodec.encode(r))
        assertEquals(r, decoded)
        assertEquals(100L, decoded.differenceMinor)
    }

    @Test
    fun theReportShowsEveryRequiredSection() {
        val rows = ShiftReportLayout.rows(report(note = "Sin novedad"), { "fecha-$it" }, { "h" }, "ahora")
        val text = rows.joinToString("\n") {
            when (it) {
                is ReportRow.Title -> it.text
                is ReportRow.Subtitle -> it.text
                is ReportRow.Heading -> it.text
                is ReportRow.Value -> "${it.label}=${it.value}"
                is ReportRow.Note -> it.text
                ReportRow.Separator -> "--"
            }
        }
        listOf(
            "NEGOCIO PRUEBA", "Turno=0F1E2D3C", "Empleado=Empleado PRUEBA", "Fondo inicial=CLP 10.000",
            "Efectivo (2)=CLP 6.000", "Débito (1)=CLP 3.000", "Crédito (1)=CLP 4.000", "Transferencia (1)=CLP 2.500",
            "TOTAL RECAUDADO=CLP 15.500", "Ingresos de caja=CLP 2.000", "Retiros confirmados=CLP 1.500",
            "Pagos anulados (1)=CLP 7.000", "Salidas con convenio=1", "Salidas con ticket especial=2",
            "EFECTIVO ESPERADO=CLP 16.500", "EFECTIVO CONTADO=CLP 16.000", "DIFERENCIA=CLP -500", "Faltante de caja.", "Sin novedad",
        ).forEach { assertTrue(it, text.contains(it)) }
    }

    @Test
    fun amountsAreAlwaysCLPWithoutDecimals() {
        // Prueba 2.
        assertEquals("CLP 10.000", CurrencySpec.CLP.format(Money(10_000)))
        assertEquals(0, CurrencySpec.CLP.decimals)
    }
}
