package com.estacionamiento.app.data.sync

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.estacionamiento.app.account.RemoteStay
import com.estacionamiento.app.account.SharedStaysGateway
import com.estacionamiento.app.account.parseActiveRefs
import com.estacionamiento.app.account.parsePausedStays
import com.estacionamiento.app.account.parseRemoteStays
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.PausedStays
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Resultado de una pasada, para las pruebas y el registro técnico. */
data class SharedStaysReport(
    /** Estancias de otro teléfono que ahora se ven aquí. */
    val imported: Int = 0,
    /** Estancias de este teléfono que salieron (o se anularon) en otro teléfono. */
    val closedElsewhere: Int = 0,
    /** Copias de otro teléfono que se quitaron porque ya salieron. */
    val removed: Int = 0,
)

/**
 * Vehículos compartidos entre teléfonos (varios operadores a la vez, cada uno con su
 * impresora). El envío ya sube al instante lo que registra cada teléfono; esto baja lo
 * que registraron los demás:
 *
 * - Una estancia activa de otro teléfono se copia aquí, sin crear operaciones: no se
 *   reenvía. Así se puede buscar por patente o por QR y cobrar su salida. El cierre y el
 *   cobro viajan con el envío normal y el servidor ya los acepta desde cualquier teléfono.
 * - Una estancia de este teléfono que salió por otro se cierra aquí con los datos del
 *   servidor («Salida registrada en otro teléfono»), sin cobro local.
 * - Una copia de otro teléfono que ya no está activa en el servidor se quita.
 *
 * Nunca toca una estancia con operaciones aún sin enviar, ni una de este teléfono cuyo
 * ingreso el servidor todavía no confirmó. Sin red no hace nada: cada teléfono sigue
 * trabajando solo y se ponen al día al volver la red.
 */
class SharedStays(
    private val db: AppDatabase,
    private val outbox: SyncOutbox,
    private val time: TimeSource,
    /** Anulaciones en curso pedidas en otros teléfonos (null en pruebas que no las usan). */
    private val paused: PausedStays? = null,
    private val gateway: () -> SharedStaysGateway?,
) {
    private val mutex = Mutex()

    /** Pasadas seguidas en que una copia de otro teléfono no aparece en el servidor. */
    private val misses = mutableMapOf<String, Int>()

    /** Activas de otro teléfono que no se pudieron copiar (código repetido aquí): no se piden otra vez. */
    private val skipped = mutableSetOf<String>()

    private var passes = 0L

    suspend fun runOnce(): SharedStaysReport = mutex.withLock {
        val gw = gateway() ?: return SharedStaysReport()
        val active = parseActiveRefs(gw.fetchActiveIdsJson())
        refreshPaused(gw)
        val myDevice = outbox.deviceId()
        val activeIds = active.mapTo(HashSet()) { it.uuid }

        // Nuevas de otros teléfonos (se piden completas) y activas aquí que ya no lo están allá.
        passes++
        skipped.retainAll(activeIds)
        val newForeign = active.filter { it.entryDeviceId != myDevice && it.uuid !in skipped && db.stayDao().getByUuid(it.uuid) == null }
            .map { it.uuid }
        val candidates = db.stayDao().activeList().filter { it.uuid !in activeIds }
            .mapNotNull { stay -> originOf(stay, myDevice)?.let { stay to it } }
        misses.keys.retainAll(candidates.mapTo(HashSet()) { it.first.uuid })
        // Una propia que el servidor no deja ver (salió por otro teléfono con otra persona) se
        // vuelve a preguntar solo de vez en cuando, para no gastar datos.
        val toAsk = candidates.filter { (stay, origin) ->
            origin == Origin.COPY || (misses[stay.uuid] ?: 0) < MISSES_TO_REMOVE || passes % RECHECK_EVERY == 0L
        }
        if (newForeign.isEmpty() && toAsk.isEmpty()) return SharedStaysReport()
        val details = parseRemoteStays(gw.fetchStaysJson(newForeign + toAsk.map { it.first.uuid })).associateBy { it.uuid }
        val fresh = newForeign.mapNotNull { details[it] }.filter { it.status == StayStatus.ACTIVE.name }
        val imported = importActive(fresh, myDevice)
        var closed = 0
        var removed = 0
        val now = time.nowMillis()
        for ((local, origin) in toAsk) {
            val remote = details[local.uuid]
            when {
                // Llegó entre las dos consultas: sigue activa.
                remote?.status == StayStatus.ACTIVE.name -> misses.remove(local.uuid)
                origin == Origin.OWN -> {
                    // Propia: solo se cierra con lo que diga el servidor. Si no se ve (RLS), se deja.
                    if (remote != null && closeFromServer(local, remote, now)) {
                        closed++
                        misses.remove(local.uuid)
                    } else {
                        misses[local.uuid] = (misses[local.uuid] ?: 0) + 1
                    }
                }
                remote != null || (misses[local.uuid] ?: 0) + 1 >= MISSES_TO_REMOVE -> {
                    if (removeCopy(local, remote, now)) removed++
                    misses.remove(local.uuid)
                }
                else -> misses[local.uuid] = (misses[local.uuid] ?: 0) + 1
            }
        }
        SharedStaysReport(imported, closed, removed)
    }

    /**
     * Anulaciones en curso de todos los teléfonos (paso 5 del servidor). Si el servidor aún no
     * lo tiene o falla, se deja lo último que se supo: no detiene la lectura de vehículos.
     */
    private suspend fun refreshPaused(gw: SharedStaysGateway) {
        val holder = paused ?: return
        try {
            holder.setRemote(parsePausedStays(gw.fetchPausedJson()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin el paso 5 o sin red: se sigue con lo último que se supo.
        }
    }

    /** Copia las activas de otros teléfonos que aún no están aquí. */
    private suspend fun importActive(active: List<RemoteStay>, myDevice: String): Int {
        val foreign = active.filter { it.entryDeviceId != myDevice }
        if (foreign.isEmpty()) return 0
        val tariffs = db.tariffDao().getAll()
        if (tariffs.isEmpty()) return 0
        var count = 0
        val now = time.nowMillis()
        db.withTransaction {
            for (r in foreign) {
                if (db.stayDao().getByUuid(r.uuid) != null) continue
                // Mismo código en dos teléfonos (muy raro): el servidor ya dejó la incidencia; aquí no se duplica.
                if (db.stayDao().getByPublicCode(r.publicCode) != null) {
                    skipped += r.uuid
                    continue
                }
                // La instantánea manda en el cobro; la tarifa local solo se usa para mostrar el nombre.
                val name = runCatching { TariffSnapshotCodec.decode(r.tariffSnapshot).name }.getOrNull()
                if (name == null) {
                    skipped += r.uuid
                    continue
                }
                val tariff = tariffs.firstOrNull { it.name == name } ?: tariffs.firstOrNull { it.active } ?: tariffs.first()
                db.stayDao().insert(
                    StayEntity(
                        publicCode = r.publicCode, plate = r.plate, plateRaw = r.plateRaw,
                        entryAt = r.entryAt, exitAt = null,
                        // El convenio de otro teléfono no existe aquí; su precio ya va en la instantánea.
                        type = if (r.type == StayType.SPECIAL_TICKET.name) StayType.SPECIAL_TICKET else StayType.NORMAL,
                        status = StayStatus.ACTIVE, tariffId = tariff.id, tariffVersion = r.tariffVersion,
                        tariffSnapshot = r.tariffSnapshot, agreementId = null, agreementSnapshot = null,
                        specialTicketId = null, totalMinor = null, paidMinor = 0, balanceMinor = null,
                        chargeBreakdown = null, notes = FROM_OTHER_PHONE,
                        // Su ticket ya se imprimió en el otro teléfono.
                        printStatus = PrintStatus.CONFIRMED,
                        createdAt = now, updatedAt = now, uuid = r.uuid, deviceId = r.entryDeviceId,
                        entryUserRef = r.entryUserId, entryShiftRef = r.entryShiftRef,
                    ),
                )
                count++
            }
        }
        return count
    }

    private enum class Origin { OWN, COPY }

    /**
     * De dónde viene una estancia activa, o null si no se puede comparar con el servidor:
     * algo suyo espera envío, o es de este teléfono y el servidor aún no guardó su ingreso.
     * Una copia es de otro teléfono y no tiene ninguna operación aquí.
     */
    private suspend fun originOf(stay: StayEntity, myDevice: String): Origin? {
        val ops = db.syncOperationDao().forStay(stay.uuid)
        if (ops.any { it.state == SyncState.PENDING || it.state == SyncState.SENDING }) return null
        if (ops.isEmpty()) {
            return if (stay.deviceId.isNotBlank() && stay.deviceId != myDevice) Origin.COPY else null
        }
        val entry = ops.firstOrNull { it.type == SyncOperationType.STAY_ENTRY_REGISTERED } ?: return null
        return if (entry.state == SyncState.SYNCED || entry.state == SyncState.CONFLICT) Origin.OWN else null
    }

    private suspend fun closeFromServer(local: StayEntity, remote: RemoteStay, now: Long): Boolean {
        val status = when (remote.status) {
            StayStatus.CLOSED.name -> StayStatus.CLOSED
            StayStatus.VOIDED.name -> StayStatus.VOIDED
            else -> return false
        }
        if (status == StayStatus.CLOSED && (remote.exitAt == null || remote.totalClp == null)) return false
        db.stayDao().update(
            local.copy(
                status = status,
                exitAt = remote.exitAt,
                totalMinor = remote.totalClp,
                paidMinor = remote.paidClp,
                balanceMinor = remote.balanceClp,
                chargeBreakdown = remote.chargeBreakdown,
                notes = listOfNotNull(local.notes, if (status == StayStatus.CLOSED) CLOSED_ELSEWHERE else VOIDED_ELSEWHERE)
                    .joinToString("\n"),
                updatedAt = now,
            ),
        )
        return true
    }

    /** Quita la copia; si algo de este teléfono la referencia (p. ej. una reimpresión), la cierra. */
    private suspend fun removeCopy(local: StayEntity, remote: RemoteStay?, now: Long): Boolean = try {
        db.stayDao().delete(local)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: SQLiteConstraintException) {
        if (remote != null) {
            closeFromServer(local, remote, now)
        } else {
            db.stayDao().update(
                local.copy(status = StayStatus.VOIDED, notes = listOfNotNull(local.notes, CLOSED_ELSEWHERE).joinToString("\n"), updatedAt = now),
            )
            true
        }
    }

    companion object {
        /** Una copia ausente se quita recién a la segunda pasada, por si la consulta fue justo antes de un cambio. */
        const val MISSES_TO_REMOVE = 2

        /** Cada cuántas pasadas se vuelve a preguntar por una propia que el servidor no deja ver. */
        const val RECHECK_EVERY = 12L
        const val FROM_OTHER_PHONE = "Ingreso registrado en otro teléfono"
        const val CLOSED_ELSEWHERE = "Salida registrada en otro teléfono"
        const val VOIDED_ELSEWHERE = "Anulada en otro teléfono"
    }
}

/**
 * Repite [runOnce] cada [intervalMillis] mientras [shouldRun] diga que sí (app a la vista
 * y alguien con sesión). [poke] adelanta la siguiente pasada. Un error de red no detiene
 * nada: se intenta otra vez en la siguiente vuelta.
 */
class SharedStaysPoller(
    private val scope: CoroutineScope,
    private val shouldRun: suspend () -> Boolean,
    private val runOnce: suspend () -> Unit,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
    private val onError: (Throwable) -> Unit = {},
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (true) {
                if (runCatching { shouldRun() }.getOrDefault(false)) {
                    try {
                        runOnce()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        onError(e)
                    }
                }
                withTimeoutOrNull(intervalMillis) { wake.receive() }
            }
        }
    }

    fun poke() {
        wake.trySend(Unit)
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        /** Cinco segundos: en la caseta se siente al instante y gasta muy pocos datos. */
        const val DEFAULT_INTERVAL_MILLIS = 5_000L
    }
}
