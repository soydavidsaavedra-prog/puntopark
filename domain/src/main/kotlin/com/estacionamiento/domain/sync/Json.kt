package com.estacionamiento.domain.sync

/**
 * Escritor JSON mínimo y determinista (claves en orden de inserción) para el
 * contenido de las operaciones. Solo admite los tipos que usan los payloads.
 */
class JsonObjectBuilder {
    private val entries = mutableListOf<Pair<String, String>>()

    fun put(key: String, value: String?) = apply { entries += key to (value?.let(::quote) ?: "null") }
    fun put(key: String, value: Long?) = apply { entries += key to (value?.toString() ?: "null") }
    fun put(key: String, value: Int?) = apply { entries += key to (value?.toString() ?: "null") }
    fun put(key: String, value: Boolean) = apply { entries += key to value.toString() }

    fun build(): String = entries.joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:$v" }

    companion object {
        fun quote(s: String): String {
            val sb = StringBuilder(s.length + 2).append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
                }
            }
            return sb.append('"').toString()
        }
    }
}

fun jsonObject(block: JsonObjectBuilder.() -> Unit): String = JsonObjectBuilder().apply(block).build()
