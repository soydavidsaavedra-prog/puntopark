package com.estacionamiento.domain

import com.estacionamiento.core.Money
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.report.Csv
import com.estacionamiento.domain.report.ReportAggregator
import com.estacionamiento.domain.report.ReportPayment
import com.estacionamiento.domain.report.ReportStay
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.SyncCompatibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class CashAndReportTest {

    // --- Caja ---

    private val payments = listOf(
        ShiftPayment(Money(1_000), "Efectivo", PaymentMethodKind.CASH, voided = false),
        ShiftPayment(Money(500), "Efectivo", PaymentMethodKind.CASH, voided = true),
        ShiftPayment(Money(2_000), "Tarjeta", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(300), "Otro", PaymentMethodKind.UNSPECIFIED, voided = false),
    )
    private val moves = listOf(
        CashMove(CashMovementType.DEPOSIT, Money(5_000)),
        CashMove(CashMovementType.WITHDRAWAL, Money(2_000)),
        CashMove(CashMovementType.ADJUSTMENT, Money(-100)),
    )

    @Test
    fun expectedCashCountsOnlyValidCashPaymentsAndMovements() {
        val s = ShiftCalculator.summarize(Money(10_000), payments, moves)
        assertEquals(Money(1_000), s.cashSales)
        assertEquals(Money(2_000), s.electronicSales)
        assertEquals(Money(300), s.unclassifiedSales)
        assertEquals(1, s.voidedCount)
        assertEquals(Money(500), s.voidedAmount)
        assertEquals(3, s.paymentCount)
        assertEquals(Money(10_000 + 1_000 + 5_000 - 2_000 - 100), s.expectedCash)
        assertEquals(mapOf("Efectivo" to Money(1_000), "Tarjeta" to Money(2_000), "Otro" to Money(300)), s.byMethod)
    }

    @Test
    fun closingRequiresCountAndExplainsDifferences() {
        val s = ShiftCalculator.summarize(Money(0), payments, emptyList())
        assertNotNull(ShiftCalculator.closeError(s, null, null))
        assertNotNull(ShiftCalculator.closeError(s, Money(-1), null))
        assertNull(ShiftCalculator.closeError(s, Money(1_000), null))
        assertNotNull(ShiftCalculator.closeError(s, Money(900), null))
        assertNull(ShiftCalculator.closeError(s, Money(900), "Faltan 100"))
        assertEquals(Money(-100), ShiftCalculator.difference(s, Money(900)))
    }

    @Test
    fun openAndMovementValidation() {
        assertNotNull(ShiftCalculator.openError(Money(0), alreadyOpen = true))
        assertNotNull(ShiftCalculator.openError(null, false))
        assertNotNull(ShiftCalculator.openError(Money(-5), false))
        assertNull(ShiftCalculator.openError(Money(0), false))
        assertNotNull(ShiftCalculator.movementError(CashMovementType.WITHDRAWAL, Money(-5), "x"))
        assertNotNull(ShiftCalculator.movementError(CashMovementType.DEPOSIT, Money(5), " "))
        assertNotNull(ShiftCalculator.movementError(CashMovementType.DEPOSIT, Money.ZERO, "x"))
        assertNull(ShiftCalculator.movementError(CashMovementType.ADJUSTMENT, Money(-5), "Error de conteo"))
    }

    // --- Reportes ---

    private val day = 86_400_000L
    private fun stay(code: String, entry: Long, exit: Long?, status: StayStatus, total: Long?, paid: Long, type: String?, source: PricingSource?) =
        ReportStay(code, "PRUEBA0$code", type, entry, exit, status, total?.let(::Money), Money(paid), total?.let { Money(it - paid) }, source)

    @Test
    fun aggregateCountsOnlyThePeriod() {
        val stays = listOf(
            stay("1", 10, 20, StayStatus.CLOSED, 1_000, 1_000, "Auto", PricingSource.TARIFF),
            stay("2", 30, 40, StayStatus.CLOSED, 2_000, 1_500, "Moto", PricingSource.AGREEMENT),
            stay("3", 50, null, StayStatus.ACTIVE, null, 0, null, null),
            stay("4", 60, 70, StayStatus.VOIDED, null, 0, "Auto", null),
            stay("5", day + 1, day + 2, StayStatus.CLOSED, 9_000, 9_000, "Auto", PricingSource.TARIFF),
        )
        val pays = listOf(
            ReportPayment(20, Money(1_000), "Efectivo", false),
            ReportPayment(40, Money(1_500), "Tarjeta", false),
            ReportPayment(41, Money(100), "Efectivo", true),
            ReportPayment(day + 2, Money(9_000), "Efectivo", false),
        )
        val r = ReportAggregator.aggregate(0, day, stays, pays)
        assertEquals(4, r.entries)
        assertEquals(2, r.exits)
        assertEquals(1, r.voidedStays)
        assertEquals(Money(3_000), r.charged)
        assertEquals(Money(2_500), r.collected)
        assertEquals(Money(500), r.pendingBalance)
        assertEquals(1, r.voidedPayments)
        assertEquals(Money(100), r.voidedPaymentsAmount)
        assertEquals(mapOf("Auto" to 2, "Moto" to 1, ReportAggregator.NO_VEHICLE_TYPE to 1), r.entriesByVehicleType)
        assertEquals(mapOf(PricingSource.TARIFF to 1, PricingSource.AGREEMENT to 1), r.exitsBySource)
    }

    @Test
    fun csvQuotesAndNeutralizesFormulas() {
        assertEquals("a,\"b,c\",\"d\"\"e\",'=1+1,'-5,", Csv.row(listOf("a", "b,c", "d\"e", "=1+1", "-5", null)))
        val doc = Csv.stays(listOf(stay("1", 0, 60_000, StayStatus.CLOSED, 1_000, 1_000, "Auto", PricingSource.TARIFF)), ZoneOffset.UTC)
        val lines = doc.split("\r\n")
        assertEquals(Csv.row(Csv.STAY_HEADER), lines[0])
        assertEquals("1,PRUEBA01,Auto,1970-01-01 00:00:00,1970-01-01 00:01:00,CLOSED,1000,1000,0,TARIFF", lines[1])
        assertTrue(doc.endsWith("\r\n"))
        assertEquals("fecha,importe,metodo,anulado\r\n1970-01-01 00:00:00,100,Efectivo,si\r\n",
            Csv.payments(listOf(ReportPayment(0, Money(100), "Efectivo", true)), ZoneOffset.UTC))
    }

    // --- Operaciones nuevas y compuerta de envío ---

    @Test
    fun theAppSendsWhatServerV3Accepts() {
        // El servidor v1 no conocía las operaciones nuevas; el v2 (migración 20261022000100) sí.
        assertFalse(SyncOperationType.PAYMENT_VOIDED in SyncCompatibility.SERVER_V1)
        assertFalse(SyncOperationType.SHIFT_OPENED in SyncCompatibility.SERVER_V1)
        assertEquals(SyncOperationType.entries.toSet() - SyncOperationType.SPECIAL_TICKET_USED, SyncCompatibility.SERVER_V2)
        assertFalse(SyncOperationType.SPECIAL_TICKET_USED in SyncCompatibility.SERVER_V2)
        // Con la migración v3 aplicada el servidor recibe también el uso de tickets.
        assertEquals(SyncOperationType.entries.toSet(), SyncCompatibility.SERVER_V3)
        assertEquals(SyncCompatibility.SERVER_V3, SyncCompatibility.sendable)
    }

    @Test
    fun newPayloadsAreDeterministicJson() {
        assertEquals(
            """{"paymentUuid":"p","stayUuid":"s","amountClp":100,"voidedAt":5,"reason":"Duplicado"}""",
            OperationPayloads.paymentVoided("p", "s", 100, 5, "Duplicado"),
        )
        assertEquals(
            """{"shiftUuid":"t","closedAt":9,"expectedCashClp":1000,"declaredCashClp":900,"differenceClp":-100,"note":null}""",
            OperationPayloads.shiftClosed("t", 9, 1_000, 900, -100, null),
        )
        assertTrue(OperationPayloads.specialTicketIssued("i", "C", "N", "FREE", 0, null, 1, 0, null, 0).contains("\"maxDurationMinutes\":null,\"maxUses\":1"))
    }
}
