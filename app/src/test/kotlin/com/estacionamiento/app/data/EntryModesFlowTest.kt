package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.AgreementDraft
import com.estacionamiento.app.data.repository.AgreementRepository
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Atajos de tarifa del ingreso (normal, camión y cliente exclusivo) sobre Room
 * real y sin red. Precios arbitrarios para verificar la aritmética, no tarifas reales.
 */
@RunWith(RobolectricTestRunner::class)
class EntryModesFlowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "entry-modes-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var tariffs: TariffRepository
    private lateinit var agreements: AgreementRepository
    private var normalId = 0L
    private var truckTariffId = 0L
    private var dailyId = 0L
    private var truckTypeId = 0L
    private var methodId = 0L

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Normal prueba", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1000), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        stays = StayRepository(db, clock, SyncOutbox(db, clock))
        tariffs = TariffRepository(db, clock)
        agreements = AgreementRepository(db, clock)
        truckTypeId = db.vehicleTypeDao().getByName("Camión")!!.id
        normalId = ok(tariffs.save(null, hourly))
        truckTariffId = ok(tariffs.save(null, hourly.copy(name = "Camión prueba", unitPrice = Money(3000), vehicleTypeId = truckTypeId)))
        dailyId = ok(tariffs.save(null, hourly.copy(name = "Diaria prueba", mode = TariffMode.FLAT, unitPrice = Money(5000), unitMinutes = 0, fractionMinutes = 0)))
        methodId = ok(PaymentMethodRepository(db, clock).add("Metodo A"))
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun <T> ok(r: AppResult<T>): T = (r as AppResult.Ok).value

    private suspend fun dailyAgreement(name: String = "Cliente exclusivo prueba", kind: AgreementKind = AgreementKind.AGREED_TARIFF) =
        ok(agreements.save(null, AgreementDraft(name, null, null, kind, 0, dailyId.takeIf { kind == AgreementKind.AGREED_TARIFF }, null, now - 1, null)))

    private suspend fun enter(plate: String, tariffId: Long, vehicleTypeId: Long? = null, agreementId: Long? = null, mode: EntryMode = EntryMode.NORMAL) =
        stays.registerEntry(plate, tariffId, null, Uuids.random(), vehicleTypeId, agreementId, mode)

    private fun created(r: AppResult<EntryOutcome>) = ((r as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun totalAfter(stayId: Long, minutes: Long): Long {
        now += minutes * 60_000
        return ok(stays.quote(stayId, now, currency)).total.minor
    }

    @Test
    fun normalEntryKeepsTheNormalTariffAndItsVersion() = runTest {
        val stay = created(enter("NORM11", normalId))
        assertEquals(normalId, stay.tariffId)
        assertEquals(1, stay.tariffVersion)
        assertEquals(StayType.NORMAL, stay.type)
        assertNull(stay.agreementId)
        assertTrue(db.operationLogDao().forStay(stay.id).single().details.contains("modalidad=NORMAL"))
        // El ingreso normal envía el mismo contenido que en v1: sin claves nuevas.
        val payload = db.syncOperationDao().forStay(stay.uuid).single().payload
        assertFalse(payload.contains("entryMode"))
        assertEquals(1000L, totalAfter(stay.id, 60))
    }

    @Test
    fun truckEntryUsesTheTruckTariffAndIsTraced() = runTest {
        val stay = created(enter("CAMI11", truckTariffId, truckTypeId, mode = EntryMode.TRUCK))
        assertEquals(truckTariffId, stay.tariffId)
        assertEquals("Camión", stay.vehicleTypeName)
        assertEquals("Camión", TariffSnapshotCodec.decode(stay.tariffSnapshot).vehicleTypeName)
        assertTrue(db.operationLogDao().forStay(stay.id).single().details.contains("modalidad=TRUCK"))
        val op = db.syncOperationDao().forStay(stay.uuid).single()
        assertTrue(op.payload.contains("\"entryMode\":\"TRUCK\""))
        assertEquals(3000L, totalAfter(stay.id, 60))
        // La tarifa de camión no se puede usar sin el tipo «Camión».
        assertTrue(enter("CAMI12", truckTariffId) is AppResult.Err)
    }

    @Test
    fun exclusiveEntryFixesTheDailyTariffAndTheAgreement() = runTest {
        val agreementId = dailyAgreement()
        val stay = created(enter("EXCL11", dailyId, agreementId = agreementId, mode = EntryMode.EXCLUSIVE))
        assertEquals(StayType.AGREEMENT, stay.type)
        assertEquals(agreementId, stay.agreementId)
        assertEquals(dailyId, stay.tariffId)
        assertTrue(stay.agreementSnapshot!!.contains("Cliente exclusivo prueba"))
        val audit = db.operationLogDao().forStay(stay.id).map { it.type to it.details }
        assertTrue(audit.any { it.first == OperationType.STAY_CREATED && it.second.contains("modalidad=EXCLUSIVE") && it.second.contains("convenio=$agreementId") })
        assertTrue(audit.any { it.first == OperationType.AGREEMENT_APPLIED && it.second.contains("en_ingreso=true") })

        // Cambiar después la tarifa diaria no cambia la de un vehículo que ya está dentro.
        tariffs.save(dailyId, hourly.copy(name = "Diaria prueba", mode = TariffMode.FLAT, unitPrice = Money(9000), unitMinutes = 0, fractionMinutes = 0))
        assertEquals(5000L, totalAfter(stay.id, 600))
        // No se le puede aplicar otro convenio al cobrar.
        val other = ok(agreements.save(null, AgreementDraft("Otro prueba", null, null, AgreementKind.PERCENT_DISCOUNT, 1000, null, null, now - 1, null)))
        assertTrue(stays.quote(stay.id, now, currency, com.estacionamiento.app.data.repository.PricingChoice(agreementId = other)) is AppResult.Err)

        val receipt = ok(stays.checkout(CheckoutRequest(stay.id, now, Money(5000), methodId, null, "k-excl"), false, currency))
        assertEquals(PricingSource.AGREEMENT, receipt.stay.pricingSource)
        assertEquals(StayType.AGREEMENT, receipt.stay.type)
        assertEquals(5000L, receipt.stay.totalMinor)
    }

    @Test
    fun unavailableModesNeverRegisterWithAnotherTariff() = runTest {
        // Cliente exclusivo sin convenio elegido.
        assertTrue(enter("FALL11", dailyId, mode = EntryMode.EXCLUSIVE) is AppResult.Err)
        // Convenio que no es de tarifa acordada.
        val percent = dailyAgreement("Porcentaje prueba", AgreementKind.PERCENT_DISCOUNT)
        assertTrue(enter("FALL12", dailyId, agreementId = percent, mode = EntryMode.EXCLUSIVE) is AppResult.Err)
        // Convenio correcto, pero con una tarifa distinta de la suya.
        val daily = dailyAgreement()
        assertTrue(enter("FALL13", normalId, agreementId = daily, mode = EntryMode.EXCLUSIVE) is AppResult.Err)
        // Convenio desactivado.
        agreements.setActive(daily, false)
        assertTrue(enter("FALL14", dailyId, agreementId = daily, mode = EntryMode.EXCLUSIVE) is AppResult.Err)
        assertEquals(0, db.stayDao().countAll())
    }

    @Test
    fun entriesWorkOfflineAndStayQueuedOnce() = runTest {
        val agreementId = dailyAgreement()
        val requestId = Uuids.random()
        val first = created(stays.registerEntry("OFFL11", dailyId, null, requestId, null, agreementId, EntryMode.EXCLUSIVE))
        // Un reintento del mismo formulario no crea otra estancia ni otra operación.
        val again = (stays.registerEntry("OFFL11", dailyId, null, requestId, null, agreementId, EntryMode.EXCLUSIVE) as AppResult.Ok).value
        assertTrue((again as EntryOutcome.Created).replayed)
        assertEquals(first.id, again.stay.id)
        val ops = db.syncOperationDao().forStay(first.uuid)
        assertEquals(listOf(SyncOperationType.STAY_ENTRY_REGISTERED), ops.map { it.type })
        assertEquals(SyncState.PENDING, ops.single().state)
        assertEquals(1, db.stayDao().countAll())
    }
}
