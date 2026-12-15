package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.repository.BackupRepository
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.ConfigRepository
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.PricingChoice
import com.estacionamiento.app.data.repository.RestoreRepository
import com.estacionamiento.app.data.repository.SpecialTicketDraft
import com.estacionamiento.app.data.repository.SpecialTicketRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.backup.BackupIdentity
import com.estacionamiento.domain.config.ServerConfig
import com.estacionamiento.domain.config.ServerConfigParser
import com.estacionamiento.domain.config.ServerPaymentMethod
import com.estacionamiento.domain.config.ServerTariff
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffTier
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
import java.io.File

/**
 * Cuentas individuales (autor de cada operación y permisos), uso de tickets en la cola,
 * descarga de configuración y restauración de copias, sobre Room real.
 * Datos de PRUEBA y precios arbitrarios.
 */
@RunWith(RobolectricTestRunner::class)
class AccountsConfigRestoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "cuentas-config-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var operators: OperatorRepository
    private var tariffId = 0L
    private var cashId = 0L

    private val employee = "aaaaaaaa-0000-4000-8000-000000000001"
    private val supervisor = "aaaaaaaa-0000-4000-8000-000000000002"

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1200), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        operators = OperatorRepository(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
        cashId = (PaymentMethodRepository(db, clock).add("Efectivo prueba", PaymentMethodKind.CASH) as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        File(context.filesDir, "restauracion-prueba").deleteRecursively()
    }

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), null) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun pay(stayId: Long, choice: PricingChoice = PricingChoice()): AppResult<*> {
        val q = (stays.quote(stayId, now, currency, choice) as AppResult.Ok).value
        return stays.checkout(CheckoutRequest(stayId, now, q.due, cashId, null, Uuids.random(), choice), false, currency)
    }

    // ───────────── Cuentas individuales ─────────────

    @Test
    fun everyRecordCarriesTheVerifiedWorker() = runTest {
        assertEquals(TestSession.OWNER, (operators.current() as Operator.Member).userId)
        TestSession.handOver(db, clock, employee, "Empleada prueba", StaffRole.EMPLOYEE)
        assertEquals(Operator.Member(employee, "Empleada prueba", StaffRole.EMPLOYEE), operators.current())

        val stay = enter("CTA111")
        now += 61 * 60_000
        assertTrue(pay(stay.id) is AppResult.Ok)

        val closed = db.stayDao().getById(stay.id)!!
        assertEquals(employee, closed.entryUserRef)
        assertEquals(employee, closed.exitUserRef)
        assertEquals(employee, db.paymentDao().forStay(stay.id).single().userRef)
        val ops = db.syncOperationDao().forStay(stay.uuid)
        assertTrue(ops.isNotEmpty() && ops.all { it.actorUserRef == employee })
        assertTrue(db.operationLogDao().forStay(stay.id).all { it.actorUserRef == employee })
        assertTrue(db.operationLogDao().latest(20).any { it.type == OperationType.OPERATOR_CHANGED && it.details.startsWith("inicio_sesion;usuario=$employee") })
    }

    @Test
    fun voidsNeedASupervisorAndWithoutSessionNothingOperates() = runTest {
        TestSession.handOver(db, clock, employee, "Empleada prueba", StaffRole.EMPLOYEE)
        val stay = enter("CTA222")
        val denied = stays.voidStay(stay.id, "prueba de permiso")
        assertTrue(denied is AppResult.Err && (denied.error as AppError.Validation).message.contains("Empleado"))

        operators.setVerified(supervisor, "Supervisora prueba", StaffRole.SUPERVISOR)
        assertTrue(stays.voidStay(stay.id, "prueba de permiso") is AppResult.Ok)
        assertTrue(db.operationLogDao().forStay(stay.id).any { it.type == OperationType.STAY_VOIDED && it.actorUserRef == supervisor })

        operators.clear("cierre_de_sesion")
        assertEquals(Operator.Anonymous, operators.current())
        // Prueba 3: sin sesión no se registra nada, aunque la caja siga abierta.
        val noSession = stays.registerEntry("CTA223", tariffId, null, Uuids.random(), null)
        assertTrue(noSession is AppResult.Err && noSession.error.message.contains("Inicia sesión"))
        assertEquals(1, db.stayDao().countAll())
        val logs = db.operationLogDao().latest(50).filter { it.type == OperationType.OPERATOR_CHANGED }
        assertTrue(logs.any { it.details.startsWith("fin_sesion;usuario=$supervisor") })
    }

    // ───────────── Uso de tickets especiales ─────────────

    @Test
    fun aTicketUseIsQueuedOnceAndTravelsAfterItsEntry() = runTest {
        val settings = SyncSettings(db, clock)
        settings.enable()
        val tickets = SpecialTicketRepository(db, clock, outbox)
        val ticket = (tickets.issue(SpecialTicketDraft("Evento prueba", null, SpecialTicketMode.FLAT_PRICE, 500, null, null, 1, now - 1, null)) as AppResult.Ok).value
        val stay = enter("TKT111")
        now += 30 * 60_000
        assertTrue(pay(stay.id, PricingChoice(specialTicketCode = ticket.validationCode)) is AppResult.Ok)

        val use = db.specialTicketDao().usesForStay(stay.id).single()
        val ops = db.syncOperationDao().forStay(stay.uuid)
        val useOp = ops.single { it.type == SyncOperationType.SPECIAL_TICKET_USED }
        assertEquals(use.uuid, useOp.entityUuid)
        assertEquals(outbox.entryOperationId(stay.uuid), useOp.causationOperationId)
        assertTrue(useOp.payload.contains(ticket.uuid) && useOp.payload.contains(use.uuid))

        // Con el servidor v3 sale una sola vez, después del ingreso y de la emisión del ticket.
        val sendable = RoomOutboxStore(db, outbox, settings).nextPending(50).map { it.operationId }
        assertEquals(1, sendable.count { it == useOp.operationId })
        assertTrue(ops.all { it.operationId in sendable })
        assertTrue(sendable.indexOf(useOp.operationId) > sendable.indexOf(outbox.entryOperationId(stay.uuid)))
    }

    // ───────────── Configuración del servidor ─────────────

    private fun serverTariff(id: String, price: Long, version: Int, active: Boolean = true) = ServerTariff(
        remoteId = id, name = "Servidor $id".take(20), active = active, version = version,
        params = hourly.copy(name = "Servidor $id".take(20), unitPrice = Money(price), version = version),
        validFrom = now - 1, validTo = null,
    )

    private fun config(tariffs: List<ServerTariff>, methods: List<ServerPaymentMethod>) =
        ServerConfig(tariffs, methods, ServerConfigParser.fingerprint(tariffs, methods))

    @Test
    fun aServerConfigurationIsAppliedOnceAndVersioned() = runTest {
        val repo = ConfigRepository(db, clock)
        val t1 = "7a000000-0000-4000-8000-0000000000a1"
        val m1 = "7b000000-0000-4000-8000-0000000000b1"
        val methods = listOf(
            ServerPaymentMethod(m1, "Efectivo prueba", PaymentMethodKind.CASH, true, 0),
            ServerPaymentMethod("7b000000-0000-4000-8000-0000000000b2", "Tarjeta prueba", PaymentMethodKind.ELECTRONIC, true, 1),
        )
        val first = (repo.apply(config(listOf(serverTariff(t1, 1000, 1)), methods), "CLP") as AppResult.Ok).value
        assertEquals(1, first.newTariffs)
        assertEquals(1, first.newMethods) // el efectivo creado a mano se vincula, no se duplica
        assertEquals(m1, db.paymentMethodDao().getById(cashId)!!.remoteUuid)
        val local = db.tariffDao().getAll().single { it.remoteUuid == t1 }
        assertEquals(1000L, local.unitPriceMinor)
        assertEquals(1, local.remoteVersion)

        // La misma configuración otra vez no cambia nada.
        val again = (repo.apply(config(listOf(serverTariff(t1, 1000, 1)), methods), "CLP") as AppResult.Ok).value
        assertTrue(again.isEmpty)

        // Una versión nueva crea una versión local; las estancias anteriores conservan su instantánea.
        val updated = (repo.apply(config(listOf(serverTariff(t1, 1100, 2)), methods), "CLP") as AppResult.Ok).value
        assertEquals(1, updated.updatedTariffs)
        val v2 = db.tariffDao().getById(local.id)!!
        assertEquals(1100L, v2.unitPriceMinor)
        assertEquals(2, v2.version)
        assertEquals(2, v2.remoteVersion)
        assertEquals(1, db.operationLogDao().latest(50).count { it.type == OperationType.CONFIG_DOWNLOADED && it.details.contains("tarifas_cambiadas=1") })
    }

    @Test
    fun theServerGeneralTariffTakesOverThePhoneOneWithItsTiersAndButton() = runTest {
        val repo = ConfigRepository(db, clock)
        val local = hourly.copy(name = "General", unitMinutes = 20, fractionMinutes = 20, unitPrice = Money(500),
            quickMode = TariffQuickMode.GENERAL)
        val localId = (TariffRepository(db, clock).save(null, local) as AppResult.Ok).value
        val g = "7a000000-0000-4000-8000-0000000000c1"
        val tiers = listOf(TariffTier(20, Money(500)), TariffTier(40, Money(800)), TariffTier(60, Money(1500)))
        val st = ServerTariff(
            remoteId = g, name = "General", active = true, version = 1,
            params = local.copy(quickMode = null, graceMinutes = 2, graceMode = GraceMode.ALWAYS_DEDUCTED, tiers = tiers, version = 1),
            validFrom = now - 1, validTo = null,
        )
        val methods = listOf(ServerPaymentMethod("7b000000-0000-4000-8000-0000000000b1", "Efectivo prueba", PaymentMethodKind.CASH, true, 0))
        val plan = (repo.apply(config(listOf(st), methods), "CLP") as AppResult.Ok).value
        assertEquals(0, plan.newTariffs)
        val linked = db.tariffDao().getById(localId)!!
        assertEquals(g, linked.remoteUuid)
        assertEquals(TariffQuickMode.GENERAL, linked.quickMode)
        assertEquals("20=500, 40=800, 60=1500", linked.tiers)
        assertEquals(2, linked.graceMinutes)
        assertEquals(1, db.tariffDao().getAll().count { it.name == "General" })

        // Un cambio de tramos en el panel llega como versión nueva.
        val st2 = st.copy(version = 2, params = st.params.copy(tiers = tiers.dropLast(1), version = 2))
        assertEquals(1, (repo.apply(config(listOf(st2), methods), "CLP") as AppResult.Ok).value.updatedTariffs)
        assertEquals("20=500, 40=800", db.tariffDao().getById(localId)!!.tiers)
    }

    @Test
    fun aNewServerGeneralTariffGetsTheGeneralButtonIfFree() = runTest {
        val repo = ConfigRepository(db, clock)
        val g = "7a000000-0000-4000-8000-0000000000c2"
        val st = ServerTariff(
            remoteId = g, name = "General", active = true, version = 1,
            params = hourly.copy(name = "General", version = 1), validFrom = now - 1, validTo = null,
        )
        val methods = listOf(ServerPaymentMethod("7b000000-0000-4000-8000-0000000000b1", "Efectivo prueba", PaymentMethodKind.CASH, true, 0))
        assertEquals(1, (repo.apply(config(listOf(st), methods), "CLP") as AppResult.Ok).value.newTariffs)
        assertEquals(TariffQuickMode.GENERAL, db.tariffDao().getAll().single { it.remoteUuid == g }.quickMode)
    }

    @Test
    fun anOldOrForeignConfigurationChangesNothing() = runTest {
        val repo = ConfigRepository(db, clock)
        val t1 = "7a000000-0000-4000-8000-0000000000a1"
        val methods = listOf(ServerPaymentMethod("7b000000-0000-4000-8000-0000000000b1", "Efectivo prueba", PaymentMethodKind.CASH, true, 0))
        assertTrue(repo.apply(config(listOf(serverTariff(t1, 1000, 3)), methods), "CLP") is AppResult.Ok)
        val before = db.tariffDao().getAll()

        val stale = repo.apply(config(listOf(serverTariff(t1, 900, 2)), methods), "CLP")
        assertTrue(stale is AppResult.Err && (stale as AppResult.Err).error is AppError.Conflict)
        assertTrue(repo.apply(config(listOf(serverTariff(t1, 900, 4)), methods), "USD") is AppResult.Err)
        assertEquals(before, db.tariffDao().getAll())
        assertEquals(3, db.tariffDao().getAll().single { it.remoteUuid == t1 }.remoteVersion)
    }

    // ───────────── Restaurar una copia ─────────────

    private fun restoreRepo() = RestoreRepository(
        db, context.getDatabasePath(dbName), File(context.filesDir, "restauracion-prueba"),
        BackupRepository(db, context.getDatabasePath(dbName), clock), clock,
    )

    @Test
    fun anInvalidFileIsRejectedWithoutTouchingTheDatabase() = runTest {
        enter("RST000")
        val r = restoreRepo().stage("esto no es una base de datos".byteInputStream())
        assertTrue(r is AppResult.Err)
        assertEquals(1, db.stayDao().countAll())
        assertFalse(File(context.filesDir, "restauracion-prueba/${RestoreRepository.STAGED_NAME}").exists())
    }

    @Test
    fun aBackupIsRestoredOnlyWithConfirmationAndKeepsThisPhoneIdentity() = runTest {
        enter("RST111")
        val deviceId = outbox.deviceId()
        val copy = File(context.cacheDir, "copia-prueba.db")
        copy.outputStream().use { assertTrue(BackupRepository(db, context.getDatabasePath(dbName), clock).writeTo(it) is AppResult.Ok) }
        enter("RST222") // posterior a la copia: se pierde del teléfono al restaurar
        val seqBefore = db.syncOperationDao().maxSeq()

        val repo = restoreRepo()
        val staged = (copy.inputStream().use { repo.stage(it) } as AppResult.Ok).value
        assertEquals(1L, staged.inspection.stays)
        assertEquals(BackupIdentity.KEEP_CURRENT, staged.identity)
        assertFalse(staged.needsMigration)

        assertTrue(repo.restore(staged, "restaurar ya") is AppResult.Err)
        assertEquals(2, db.stayDao().countAll())

        val done = (repo.restore(staged, "RESTAURAR") as AppResult.Ok).value
        assertTrue(done.safetyCopy.exists())
        assertFalse(db.isOpen)

        // La app se reinicia y abre la base restaurada.
        db = AppDatabase.build(context, dbName)
        assertEquals(1, db.stayDao().countAll())
        assertEquals(deviceId, db.settingDao().getValue(Migrations.DEVICE_ID_KEY))
        assertTrue(db.operationLogDao().latest(5).any { it.type == OperationType.BACKUP_RESTORED })
        // Los números de la cola siguen desde el más alto ya usado: nunca se repiten.
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        enter("RST333")
        assertTrue(db.syncOperationDao().maxSeq() > seqBefore)
        copy.delete()
    }
}
