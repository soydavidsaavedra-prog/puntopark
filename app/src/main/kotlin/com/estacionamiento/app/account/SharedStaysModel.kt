package com.estacionamiento.app.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.OffsetDateTime

// Vehículos compartidos entre teléfonos: cada teléfono baja del servidor las estancias
// activas que registraron los demás, para que un vehículo que entró por un teléfono
// pueda salir y cobrarse por otro. Sin dependencias de Android, para probarlo en la JVM.

/** Columnas de `public.stay` que hacen falta para mostrar y cobrar una estancia de otro teléfono. */
val SHARED_STAY_COLUMNS = listOf(
    "id", "public_code", "plate", "plate_raw", "entry_at", "exit_at", "type", "status",
    "tariff_version", "tariff_snapshot", "total_clp", "paid_clp", "balance_clp", "charge_breakdown",
    "entry_device_id", "entry_user_id", "entry_shift_ref",
)

/** Una estancia tal como la guarda el servidor. */
data class RemoteStay(
    val uuid: String,
    val publicCode: String,
    val plate: String,
    val plateRaw: String,
    val entryAt: Long,
    val exitAt: Long?,
    val type: String,
    val status: String,
    val tariffVersion: Int,
    val tariffSnapshot: String,
    val totalClp: Long?,
    val paidClp: Long,
    val balanceClp: Long?,
    val chargeBreakdown: String?,
    val entryDeviceId: String,
    val entryUserId: String?,
    val entryShiftRef: String?,
)

/** Lectura de estancias con la sesión de quien desbloqueó el teléfono (RLS de miembro). */
interface SharedStaysGateway {
    /**
     * JSON (arreglo) con solo `id` y `entry_device_id` de las estancias activas de todos los
     * teléfonos. Se consulta cada pocos segundos: liviano, para no gastar datos ni la cuota.
     */
    suspend fun fetchActiveIdsJson(): String

    /** JSON (arreglo) de estas estancias, en cualquier estado (RLS decide cuáles se ven). */
    suspend fun fetchStaysJson(uuids: List<String>): String

    /**
     * JSON (arreglo de `{stay_id, requested_at}`) de las estancias dentro con una anulación en
     * curso, de cualquier teléfono (`paused_stay_ids`, paso 5 del servidor).
     */
    suspend fun fetchPausedJson(): String = "[]"
}

/** uuid de estancia → hora (ms) en que se pidió anularla. Filas incompletas se saltan. */
fun parsePausedStays(json: String): Map<String, Long> {
    val rows = Json.parseToJsonElement(json) as? JsonArray
        ?: throw IllegalArgumentException("La respuesta del servidor no es una lista")
    return rows.mapNotNull { row ->
        val o = row as? JsonObject ?: return@mapNotNull null
        val id = o["stay_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val at = o["requested_at"]?.jsonPrimitive?.contentOrNull?.let { runCatching { parseInstant(it) }.getOrNull() } ?: return@mapNotNull null
        id to at
    }.toMap()
}

/** Una estancia activa en el servidor: su id y el teléfono donde entró. */
data class ActiveStayRef(val uuid: String, val entryDeviceId: String)

/** Interpreta la respuesta liviana de [SharedStaysGateway.fetchActiveIdsJson]. */
fun parseActiveRefs(json: String): List<ActiveStayRef> {
    val rows = Json.parseToJsonElement(json) as? JsonArray
        ?: throw IllegalArgumentException("La respuesta del servidor no es una lista")
    return rows.mapNotNull { row ->
        val o = row as? JsonObject ?: return@mapNotNull null
        val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val device = o["entry_device_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        ActiveStayRef(id, device)
    }
}

/**
 * Interpreta la respuesta de PostgREST. Una fila incompleta o con datos raros se salta
 * (nunca se inventa un dato); una respuesta que no es un arreglo lanza excepción.
 */
fun parseRemoteStays(json: String): List<RemoteStay> {
    val rows = Json.parseToJsonElement(json) as? JsonArray
        ?: throw IllegalArgumentException("La respuesta del servidor no es una lista")
    return rows.mapNotNull { (it as? JsonObject)?.let(::parseRow) }
}

private fun parseRow(row: JsonObject): RemoteStay? = runCatching {
    fun text(key: String): String? = row[key]?.jsonPrimitive?.contentOrNull
    fun long(key: String): Long? = row[key]?.jsonPrimitive?.longOrNull
    RemoteStay(
        uuid = text("id")!!,
        publicCode = text("public_code")!!,
        plate = text("plate")!!,
        plateRaw = text("plate_raw") ?: text("plate")!!,
        entryAt = parseInstant(text("entry_at")!!),
        exitAt = text("exit_at")?.let(::parseInstant),
        type = text("type") ?: "NORMAL",
        status = text("status")!!,
        tariffVersion = long("tariff_version")!!.toInt(),
        tariffSnapshot = text("tariff_snapshot")!!,
        totalClp = long("total_clp"),
        paidClp = long("paid_clp") ?: 0L,
        balanceClp = long("balance_clp"),
        chargeBreakdown = text("charge_breakdown"),
        entryDeviceId = text("entry_device_id")!!,
        entryUserId = text("entry_user_id"),
        entryShiftRef = text("entry_shift_ref"),
    )
}.getOrNull()

/** PostgREST entrega `timestamptz` en ISO 8601 con zona (p. ej. `2026-12-15T20:31:05.123+00:00`). */
internal fun parseInstant(text: String): Long = OffsetDateTime.parse(text.replace(' ', 'T')).toInstant().toEpochMilli()
