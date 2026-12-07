package com.estacionamiento.domain.sync

/**
 * Una operación de la cola tal como viaja a `ingest_operations`
 * (supabase/CONTRATO_SINCRONIZACION.md §1). Solo lleva campos inmutables: el
 * servidor calcula un hash de todo lo recibido, así que un reintento debe
 * enviar exactamente lo mismo o se rechaza como `operation_id_reutilizado`.
 */
data class WireOperation(
    val operationId: String,
    val seq: Long,
    val type: String,
    val entityType: String,
    val entityUuid: String,
    val stayUuid: String?,
    val causationOperationId: String?,
    val deviceId: String,
    val actorUserRef: String?,
    val shiftRef: String?,
    val authorization: String,
    val schemaVersion: Int,
    /** Texto JSON guardado en Room; el servidor lo acepta como texto. */
    val payload: String,
    val createdAt: Long,
)

/** Una línea de la respuesta del servidor (§2). */
data class WireResult(val operationId: String, val status: String, val note: String?)

class SyncWireException(message: String) : IllegalArgumentException(message)

object SyncWire {
    const val MAX_BATCH = 100

    fun encodeBatch(ops: List<WireOperation>): String {
        require(ops.size in 1..MAX_BATCH) { "Un lote lleva de 1 a $MAX_BATCH operaciones" }
        return ops.joinToString(",", "[", "]") { op ->
            jsonObject {
                put("operationId", op.operationId)
                put("seq", op.seq)
                put("type", op.type)
                put("entityType", op.entityType)
                put("entityUuid", op.entityUuid)
                put("stayUuid", op.stayUuid)
                put("causationOperationId", op.causationOperationId)
                put("deviceId", op.deviceId)
                put("actorUserRef", op.actorUserRef)
                put("shiftRef", op.shiftRef)
                put("authorization", op.authorization)
                put("schemaVersion", op.schemaVersion)
                put("payload", op.payload)
                put("createdAt", op.createdAt)
            }
        }
    }

    /** Lee la lista de respuestas. Cualquier forma inesperada lanza [SyncWireException]. */
    fun decodeResults(json: String): List<WireResult> {
        val root = MiniJson(json).parseDocument()
        if (root !is List<*>) throw SyncWireException("La respuesta no es una lista")
        return root.map { item ->
            if (item !is Map<*, *>) throw SyncWireException("Elemento de respuesta no es un objeto")
            val id = item["operationId"] as? String ?: throw SyncWireException("Respuesta sin operationId")
            val status = item["status"] as? String ?: throw SyncWireException("Respuesta sin status")
            val note = when (val n = item["note"]) {
                null -> null
                is String -> n
                else -> throw SyncWireException("note no es texto")
            }
            WireResult(id, status, note)
        }
    }

    /** Traduce una línea a [ServerResponse]. Un estado desconocido lanza [SyncWireException]. */
    fun toServerResponse(r: WireResult): ServerResponse = when (r.status) {
        "ACCEPTED" -> ServerResponse.Accepted(r.operationId, r.note)
        "DUPLICATE" -> ServerResponse.Duplicate(r.operationId, r.note)
        "CONFLICT" -> ServerResponse.Conflict(r.operationId, r.note ?: "conflicto")
        "REJECTED" -> ServerResponse.Rejected(r.operationId, r.note ?: "rechazada")
        "DEFERRED" -> ServerResponse.Deferred(r.operationId, r.note ?: "diferida")
        else -> throw SyncWireException("Estado desconocido: ${r.status}")
    }
}

/**
 * Lector JSON mínimo y estricto: objetos → Map, listas → List, texto → String,
 * números → Long o Double, true/false, null. Basta para las respuestas del servidor.
 */
internal class MiniJson(private val s: String) {
    private var i = 0

    fun parseDocument(): Any? {
        val v = value()
        ws()
        if (i != s.length) fail("contenido después del final")
        return v
    }

    private fun value(): Any? {
        ws()
        if (i >= s.length) fail("fin inesperado")
        return when (s[i]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> lit("true", true)
            'f' -> lit("false", false)
            'n' -> lit("null", null)
            else -> num()
        }
    }

    private fun obj(): Map<String, Any?> {
        i++
        val m = LinkedHashMap<String, Any?>()
        ws()
        if (peek() == '}') { i++; return m }
        while (true) {
            ws()
            if (peek() != '"') fail("se esperaba una clave")
            val k = str()
            ws()
            expect(':')
            m[k] = value()
            ws()
            when (next()) {
                ',' -> continue
                '}' -> return m
                else -> fail("se esperaba , o }")
            }
        }
    }

    private fun arr(): List<Any?> {
        i++
        val l = ArrayList<Any?>()
        ws()
        if (peek() == ']') { i++; return l }
        while (true) {
            l += value()
            ws()
            when (next()) {
                ',' -> continue
                ']' -> return l
                else -> fail("se esperaba , o ]")
            }
        }
    }

    private fun str(): String {
        expect('"')
        val sb = StringBuilder()
        while (true) {
            if (i >= s.length) fail("texto sin cerrar")
            when (val c = s[i++]) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (i >= s.length) fail("escape incompleto")
                    when (val e = s[i++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) fail("escape \\u incompleto")
                            sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("escape \\u inválido"))
                            i += 4
                        }
                        else -> fail("escape inválido")
                    }
                }
                else -> if (c < ' ') fail("carácter de control en texto") else sb.append(c)
            }
        }
    }

    private fun num(): Any {
        val start = i
        while (i < s.length && s[i] in "+-0123456789.eE") i++
        val t = s.substring(start, i)
        return t.toLongOrNull() ?: t.toDoubleOrNull() ?: fail("valor inválido")
    }

    private fun lit(word: String, v: Any?): Any? {
        if (!s.startsWith(word, i)) fail("valor inválido")
        i += word.length
        return v
    }

    private fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
    private fun peek(): Char? = s.getOrNull(i)
    private fun next(): Char? = s.getOrNull(i++)
    private fun expect(c: Char) { if (next() != c) fail("se esperaba $c") }
    private fun fail(msg: String): Nothing = throw SyncWireException("JSON inválido en la posición $i: $msg")
}
