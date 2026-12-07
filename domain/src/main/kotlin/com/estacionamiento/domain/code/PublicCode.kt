package com.estacionamiento.domain.code

import java.security.SecureRandom

/**
 * Código público de una estancia: 8 caracteres de un alfabeto sin caracteres
 * ambiguos (sin 0/O ni 1/I), 7 aleatorios + 1 de control.
 *
 * El alfabeto procede de `TicketFactory.newTestId()` de la demo MPT-II. El
 * carácter de control (Luhn mod 32) detecta cualquier error de un carácter y la
 * mayoría de transposiciones al teclearlo a mano, para que un error de tecleo no
 * recupere otra estancia. La unicidad la garantiza el índice único de la base de
 * datos; si hay colisión, se genera otro código.
 */
object PublicCode {
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val LENGTH = 8
    private const val N = 32
    private val random = SecureRandom()

    fun generate(rnd: java.util.Random = random): String {
        val body = buildString { repeat(LENGTH - 1) { append(ALPHABET[rnd.nextInt(N)]) } }
        return body + checkChar(body)
    }

    /** Normaliza la entrada manual: mayúsculas, sin espacios ni guiones. */
    fun normalize(input: String): String =
        input.uppercase().filterNot { it == ' ' || it == '-' || it == '_' }

    fun isValid(code: String): Boolean =
        code.length == LENGTH && code.all { it in ALPHABET } && checkChar(code.dropLast(1)) == code.last()

    /** Presentación legible: "ABCD-2345". */
    fun display(code: String): String =
        if (code.length == LENGTH) code.substring(0, 4) + "-" + code.substring(4) else code

    private fun checkChar(body: String): Char {
        var factor = 2
        var sum = 0
        for (i in body.indices.reversed()) {
            var addend = factor * ALPHABET.indexOf(body[i])
            factor = if (factor == 2) 1 else 2
            addend = addend / N + addend % N
            sum += addend
        }
        val remainder = sum % N
        return ALPHABET[(N - remainder) % N]
    }
}
