package com.estacionamiento.app.data

import android.content.Context
import androidx.room.withTransaction
import com.estacionamiento.app.account.decodeSession
import com.estacionamiento.app.data.sync.Actor
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.ServerNotes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.net.HttpURLConnection
import java.net.URL
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.account.AccountConfig
import com.estacionamiento.app.account.MemberRole
import com.estacionamiento.app.account.SupabaseAccountGateway
import com.estacionamiento.app.account.TeamMember
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.SyncOperationEntity
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.app.data.sync.toWire
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.quickaccess.DeviceCipher
import com.estacionamiento.domain.quickaccess.ProfileVault
import com.estacionamiento.domain.quickaccess.VaultStorage
import com.estacionamiento.domain.sync.MultiAuthorSync
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.SyncWire
import com.estacionamiento.domain.sync.WireResult
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Envío real de la cola contra un Supabase **local** (Docker en el runner de CI), con
 * supabase-kt, el mismo transporte de la app y las funciones del servidor. Sin las
 * variables `IT_SUPABASE_*` se omite: nunca apunta a un proyecto remoto.
 *
 * El flujo de CI crea en ese stack local un dueño y dos empleadas de PRUEBA con sus
 * perfiles; aquí solo se usan sus correos y contraseñas, como en el teléfono. El servidor
 * tiene P19 y P20, igual que dev, así que también se prueban los cobros bloqueados.
 */
@RunWith(RobolectricTestRunner::class)
class SupabaseLocalIT {
    private val env = System.getenv()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "supabase-local-it.db"
    private val clock = TimeSource.SYSTEM
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var store: RoomOutboxStore
    private lateinit var stays: StayRepository
    private lateinit var shifts: ShiftRepository
    private lateinit var operators: OperatorRepository
    private lateinit var config: AccountConfig
    private lateinit var vault: ProfileVault
    private lateinit var gateway: SupabaseAccountGateway
    private var tariffId = 0L

    private val ids = mutableMapOf<String, String>()
    private val sessions = mutableMapOf<String, String>()

    @Before
    fun setUp() = runBlocking {
        val url = env["IT_SUPABASE_URL"]
        val key = env["IT_SUPABASE_KEY"]
        assumeTrue("Sin Supabase local (IT_SUPABASE_URL / IT_SUPABASE_KEY): se omite", !url.isNullOrBlank() && !key.isNullOrBlank())
        // Solo un stack local: nada de proyectos remotos.
        assertTrue("IT_SUPABASE_URL debe ser local", url!!.startsWith("http://127.0.0.1") || url.startsWith("http://localhost"))
        initSettingsContext()
        config = AccountConfig(url, key!!)
        vault = ProfileVault(MemoryStorage(), GcmCipher(), { clock.nowMillis() }, iterations = 1_000)
        gateway = SupabaseAccountGateway(config, vault)

        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        store = RoomOutboxStore(db, outbox, SyncSettings(db, clock))
        stays = StayRepository(db, clock, outbox)
        shifts = ShiftRepository(db, clock, outbox)
        operators = OperatorRepository(db, clock)

        for (who in listOf("OWNER", "ANA", "BEA")) signIn(who)
        operators.setVerified(ids.getValue("OWNER"), "PRUEBA Dueño", StaffRole.OWNER)
        tariffId = (TariffRepository(db, clock).save(null, perMinute) as AppResult.Ok).value
        // Lo anterior queda bajo la línea base: solo viajan las operaciones de las pruebas.
        SyncSettings(db, clock).enable()
    }

    /**
     * En el teléfono androidx.startup le entrega el contexto a multiplatform-settings (que
     * supabase-kt usa por defecto); Robolectric no corre esos inicializadores.
     */
    private fun initSettingsContext() {
        for (name in listOf("com.russhwolf.settings.SettingsInitializer", "com.russhwolf.settings.NoArgProviderInitializer")) {
            val ok = runCatching {
                val c = Class.forName(name)
                c.getMethod("create", Context::class.java).invoke(c.getDeclaredConstructor().newInstance(), context)
            }.isSuccess
            if (ok) return
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(dbName)
    }

    private val perMinute = TariffParams(
        tariffId = 0, version = 0, name = "PRUEBA minuto", mode = TariffMode.PER_MINUTE, unitPrice = Money(30),
        unitMinutes = 1, fractionMinutes = 1, graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    /** Ingresa con correo y contraseña de PRUEBA y guarda la sesión en la bóveda, como el teléfono. */
    private suspend fun signIn(who: String) {
        val login = gateway.signInDetached(env.getValue("IT_${who}_EMAIL"), env.getValue("IT_PASSWORD"))
        val json = login.sessionJson()
        login.close()
        ids[who] = login.userId
        sessions[who] = json
        val role = if (who == "OWNER") StaffRole.OWNER else StaffRole.EMPLOYEE
        vault.enroll(login.userId, "PRUEBA $who", role, json, pin = null, mustChangePin = false)
    }

    /** Cambio de turno: el empleado no cierra su caja; la cierra el dueño y luego entra [who]. */
    private suspend fun operateAs(who: String) {
        if (db.shiftDao().open() != null) {
            operators.setVerified(ids.getValue("OWNER"), "PRUEBA Dueño", StaffRole.OWNER)
            assertTrue(shifts.closeShift(Money(0), null) is AppResult.Ok)
        }
        operators.setVerified(ids.getValue(who), "PRUEBA $who", StaffRole.EMPLOYEE)
        assertTrue(shifts.openShift(Money(0)) is AppResult.Ok)
    }

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random()) as AppResult.Ok).value as EntryOutcome.Created).stay

    private fun transport(who: String) =
        SupabaseAccountGateway.userSyncTransport(config, vault, ids.getValue(who), "PRUEBA IT")

    private suspend fun pass(who: String): SyncReport {
        val t = transport(who)
        try {
            return SyncEngine(store, t).runOnce()
        } finally {
            t.close()
        }
    }

    private suspend fun <T> withTransport(who: String, block: suspend (SyncTransport) -> T): T {
        val t = transport(who)
        try {
            return block(t)
        } finally {
            t.close()
        }
    }

    /** Envía [ops] tal cual con la sesión de [who], sin pasar por el motor. */
    private suspend fun rawIngest(who: String, ops: List<SyncOperationEntity>): List<WireResult> {
        val t = transport(who)
        try {
            assertTrue(t.hasSession())
            return SyncWire.decodeResults(t.ingest(outbox.deviceId(), SyncWire.encodeBatch(ops.map { it.toWire() })))
        } finally {
            t.close()
        }
    }

    private suspend fun opsOf(who: String) =
        db.syncOperationDao().nextPending(1000).filter { it.actorUserRef == ids.getValue(who) }

    /** Tipo, estado y nota del servidor de cada operación, para el mensaje de una falla. */
    private suspend fun describe(ops: List<SyncOperationEntity>) = ops.map { op ->
        val now = db.syncOperationDao().getByOperationId(op.operationId)!!
        "${now.type} ${now.state} ${now.serverNote ?: now.lastError ?: ""}"
    }.joinToString("; ")

    private suspend fun state(op: SyncOperationEntity) = db.syncOperationDao().getByOperationId(op.operationId)!!.state

    @Test
    fun eachAuthorSendsWithTheirOwnSessionAndNothingIsDuplicatedOrLost() = runBlocking {
        // A → B en el mismo teléfono: cada una con su caja y su entrada.
        operateAs("ANA")
        enter("PRB801")
        operateAs("BEA")
        enter("PRB802")
        val ana = opsOf("ANA")
        val bea = opsOf("BEA")
        val closeOfAna = opsOf("OWNER").filter { it.type == SyncOperationType.SHIFT_CLOSED }
        assertTrue(ana.size >= 2 && bea.size >= 2)
        assertEquals(1, closeOfAna.size)
        assertEquals(ana.first().shiftRef, closeOfAna.single().shiftRef)

        // Registra el teléfono sin enviar nada todavía.
        withTransport("BEA") { assertEquals(SyncReport.Outcome.DONE, SyncEngine(store, it).runOnce(untilSeq = 0).outcome) }

        // Una operación de Ana enviada con la sesión de Bea: el servidor la deja en espera, no la guarda.
        val wrong = rawIngest("BEA", ana.take(1)).single()
        assertEquals("DEFERRED", wrong.status)
        assertEquals(SyncState.PENDING, state(ana.first()))

        // Como en el teléfono: Bea está activa y Ana y el dueño tienen su sesión guardada. Se
        // envía en el orden de la cola: lo de Ana, el cierre de su caja por el dueño y después
        // la apertura de Bea (si no, el servidor vería dos cajas abiertas).
        val report = withTransport("BEA") { b ->
            withTransport("ANA") { a -> withTransport("OWNER") { o -> MultiAuthorSync(store).run(listOf(b, a, o)) } }
        }
        assertEquals(report.error, SyncReport.Outcome.DONE, report.outcome)
        val all = ana + closeOfAna + bea
        assertTrue(describe(all), all.all { state(it) == SyncState.SYNCED })

        // Reenviar lo mismo no crea nada nuevo: el servidor responde DUPLICATE.
        val again = rawIngest("ANA", ana)
        assertEquals(ana.map { it.operationId }, again.map { it.operationId })
        assertTrue(again.all { it.status == "DUPLICATE" })
    }

    @Test
    fun aDeactivatedWorkerIsRefusedAndTheirOperationsStayQueued() = runBlocking {
        operateAs("BEA")
        enter("PRB803")
        // Registra el teléfono y envía lo que había.
        assertEquals(SyncReport.Outcome.DONE, pass("BEA").outcome)
        enter("PRB804")
        val pending = opsOf("BEA")
        assertTrue(pending.isNotEmpty())

        // El dueño, con su sesión, desactiva a Bea.
        gateway.activate(ids.getValue("OWNER"), sessions.getValue("OWNER"))
        try {
            gateway.updateProfile(TeamMember(ids.getValue("BEA"), "PRUEBA Bea", MemberRole.EMPLOYEE, active = false))
        } finally {
            gateway.deactivate()
        }

        val report = pass("BEA")
        assertEquals(report.error, SyncReport.Outcome.BLOCKED, report.outcome)
        // Nada se pierde: queda en la cola hasta que el dueño la reactive.
        assertTrue(pending.all { state(it) == SyncState.PENDING })

        gateway.activate(ids.getValue("OWNER"), sessions.getValue("OWNER"))
        try {
            gateway.updateProfile(TeamMember(ids.getValue("BEA"), "PRUEBA Bea", MemberRole.EMPLOYEE, active = true))
        } finally {
            gateway.deactivate()
        }
        assertEquals(SyncReport.Outcome.DONE, pass("BEA").outcome)
        assertTrue(pending.all { state(it) == SyncState.SYNCED })
    }

    @Test
    fun truckAndDailyEntriesTravelWithTheirModeAndAreAccepted() = runBlocking {
        val tariffs = TariffRepository(db, clock)
        val truckType = db.vehicleTypeDao().getByName("Camión")!!.id
        val truckTariff = (tariffs.save(null, ConfirmedDefaults.TRUCK.copy(vehicleTypeId = truckType)) as AppResult.Ok).value
        val dailyTariff = (tariffs.save(null, ConfirmedDefaults.DAILY) as AppResult.Ok).value
        operateAs("ANA")
        val truck = ((stays.registerEntry("PRB805", truckTariff, null, Uuids.random(), truckType, null, EntryMode.TRUCK)
            as AppResult.Ok).value as EntryOutcome.Created).stay
        val daily = ((stays.registerEntry("PRB806", dailyTariff, null, Uuids.random(), null, null, EntryMode.DAILY)
            as AppResult.Ok).value as EntryOutcome.Created).stay
        assertEquals(TariffQuickMode.TRUCK, TariffSnapshotCodec.decode(truck.tariffSnapshot).quickMode)
        assertEquals(TariffQuickMode.DAILY, TariffSnapshotCodec.decode(daily.tariffSnapshot).quickMode)

        val entries = opsOf("ANA").filter { it.type == SyncOperationType.STAY_ENTRY_REGISTERED }
        assertEquals(2, entries.size)
        assertTrue(entries.any { "\"entryMode\":\"TRUCK\"" in it.payload })
        assertTrue(entries.any { "\"entryMode\":\"DAILY\"" in it.payload })

        val report = pass("ANA")
        assertEquals(report.error, SyncReport.Outcome.DONE, report.outcome)
        assertTrue(describe(entries), entries.all { state(it) == SyncState.SYNCED })

        // El servidor guardó lo mismo que envió el teléfono: el reenvío idéntico es DUPLICATE.
        assertTrue(rawIngest("ANA", entries).all { it.status == "DUPLICATE" })
    }

    // ── Cobros bloqueados (P19 y P20, aplicadas en el Supabase local de la CI como en dev) ──

    /** Llama a la API REST del stack local con la sesión de [who], como el panel. */
    private fun rest(who: String, method: String, path: String, body: String? = null): Pair<Int, String> {
        val token = decodeSession(sessions.getValue(who)).accessToken
        val c = URL(config.url + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.setRequestProperty("apikey", config.publishableKey)
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            c.disconnect()
        }
    }

    private fun rpc(who: String, fn: String, args: String) {
        val (code, text) = rest(who, "POST", "/rest/v1/rpc/$fn", args)
        assertTrue("$fn: $code $text", code in 200..299)
    }

    /** Cobros que el servidor tiene de la estadía, leídos con la sesión del dueño. */
    private fun serverPayments(stayUuid: String): Int {
        val (code, text) = rest("OWNER", "GET", "/rest/v1/payment?select=id&stay_id=eq.$stayUuid")
        assertEquals(text, 200, code)
        return Json.parseToJsonElement(text).jsonArray.size
    }

    /**
     * Un cobro de la estadía, encolado como lo hace la app (mismo formato y misma cola), con
     * la caja abierta de [who]. Débito queda declarado sin verificar (lo que concilia el dueño);
     * efectivo, recibido. Devuelve el id de la operación y el del pago.
     */
    private suspend fun enqueueCharge(who: String, stayUuid: String, debit: Boolean = false): Pair<String, String> {
        val pay = Uuids.random()
        val now = clock.nowMillis()
        val payload = if (debit) {
            OperationPayloads.payment(pay, stayUuid, 900, "PRUEBA Débito", "ELECTRONIC", "DECLARED_UNVERIFIED", null, now, "prueba-it-$pay")
        } else {
            OperationPayloads.payment(pay, stayUuid, 900, "Efectivo", "CASH", "CASH_RECEIVED", null, now, "prueba-it-$pay")
        }
        val operationId = db.withTransaction {
            outbox.enqueue(
                SyncOperationType.PAYMENT_REGISTERED, SyncEntityType.PAYMENT, pay, stayUuid, payload,
                now, outbox.deviceId(), Actor(ids.getValue(who), db.shiftDao().open()?.uuid),
                causationOperationId = outbox.entryOperationId(stayUuid),
            )
        }
        return operationId to pay
    }

    private suspend fun op(operationId: String) = db.syncOperationDao().getByOperationId(operationId)!!

    @Test
    fun aChargeOnAStayWithAReceivedPaymentIsBlockedByTheServer() = runBlocking {
        operateAs("ANA")
        val stay = enter("PRB807")
        val paymentId = enqueueCharge("ANA", stay.uuid, debit = true).second
        assertEquals(SyncReport.Outcome.DONE, pass("ANA").outcome)
        assertEquals(1, serverPayments(stay.uuid))

        // El dueño concilia el débito directamente como recibido (P18), sin pasar por «no recibido».
        rpc("OWNER", "reconcile_payment",
            """{"p_id":"${Uuids.random()}","p_payment_id":"$paymentId","p_result":"RECEIVED","p_note":"PRUEBA IT abono en cartola"}""")

        // Otro cobro de la estadía desde el teléfono: el servidor lo deja en conflicto y no lo crea (P20).
        val second = enqueueCharge("ANA", stay.uuid).first
        assertEquals(SyncReport.Outcome.DONE, pass("ANA").outcome)
        val after = op(second)
        assertEquals(describe(listOf(after)), SyncState.CONFLICT, after.state)
        assertEquals("cobro_con_pago_recibido", after.serverNote)
        assertEquals("No se cobra de nuevo: el pago de este ticket se recibió", ServerNotes.describe(after.serverNote))
        assertEquals(1, serverPayments(stay.uuid))

        // Reenviarlo devuelve lo guardado y sigue sin crear nada.
        assertEquals("CONFLICT", rawIngest("ANA", listOf(after)).single().status)
        assertEquals(1, serverPayments(stay.uuid))
    }

    @Test
    fun aNotReceivedPaymentAllowsOnlyOneAuthorizedRetry() = runBlocking {
        operateAs("ANA")
        val stay = enter("PRB808")
        val paymentId = enqueueCharge("ANA", stay.uuid, debit = true).second
        assertEquals(SyncReport.Outcome.DONE, pass("ANA").outcome)
        rpc("OWNER", "reconcile_payment",
            """{"p_id":"${Uuids.random()}","p_payment_id":"$paymentId","p_result":"NOT_RECEIVED","p_note":"PRUEBA IT sin abono"}""")

        // Sin habilitación: bloqueado.
        val blocked = enqueueCharge("ANA", stay.uuid).first
        assertEquals(SyncReport.Outcome.DONE, pass("ANA").outcome)
        assertEquals(SyncState.CONFLICT, op(blocked).state)
        assertEquals("cobro_con_pago_en_investigacion", op(blocked).serverNote)

        // El dueño habilita un nuevo intento con motivo: se acepta uno solo.
        rpc("OWNER", "authorize_payment_retry",
            """{"p_id":"${Uuids.random()}","p_payment_id":"$paymentId","p_note":"PRUEBA IT el banco confirma que no hubo cargo"}""")
        val retry = enqueueCharge("ANA", stay.uuid).first
        val third = enqueueCharge("ANA", stay.uuid).first
        assertEquals(SyncReport.Outcome.DONE, pass("ANA").outcome)
        assertEquals(describe(listOf(op(retry))), SyncState.SYNCED, op(retry).state)
        assertEquals(SyncState.CONFLICT, op(third).state)
        assertEquals("reintento_ya_usado", op(third).serverNote)
        assertEquals(2, serverPayments(stay.uuid))
    }

    private class MemoryStorage : VaultStorage {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private class GcmCipher : DeviceCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            return c.iv + c.doFinal(plain)
        }
        override fun decrypt(blob: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12)) }
                .doFinal(blob, 12, blob.size - 12)
    }
}
