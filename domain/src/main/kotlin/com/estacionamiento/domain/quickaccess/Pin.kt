package com.estacionamiento.domain.quickaccess

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Reglas del PIN personal (4 a 6 dígitos). El PIN no es una contraseña del servidor:
 * solo desbloquea en este teléfono la sesión propia de Supabase que la persona dejó
 * guardada al ingresar con su correo y contraseña.
 */
object PinPolicy {
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 6

    private val COMMON = setOf("1212", "1122", "2580", "0852", "1010", "2020", "6969", "123123", "112233", "121212", "101010")

    /** Mensaje para la pantalla si el PIN no sirve; null si sirve. Nunca repite el PIN. */
    fun problem(pin: String): String? = when {
        pin.length !in MIN_LENGTH..MAX_LENGTH || !pin.all { it in '0'..'9' } -> "El PIN debe tener entre 4 y 6 números."
        pin.toSet().size == 1 -> "El PIN no puede repetir un solo número."
        isSequence(pin) -> "El PIN no puede ser una secuencia como 1234 o 4321."
        pin in COMMON -> "Ese PIN es demasiado común. Elige otro."
        else -> null
    }

    private fun isSequence(pin: String): Boolean {
        val steps = pin.zipWithNext { a, b -> b - a }
        return steps.all { it == 1 } || steps.all { it == -1 }
    }
}

/** Intentos fallidos y bloqueo de un perfil en este teléfono. */
data class LockState(val failures: Int = 0, val lockedUntil: Long = 0, val lastAttemptAt: Long = 0)

/**
 * Bloqueo progresivo: 3 fallos = 30 s, 4 = 1 min, 5 = 5 min, 6–7 = 15 min, 8–9 = 30 min.
 * Al décimo fallo se borra la sesión guardada de ese perfil: hay que volver a ingresar
 * con correo y contraseña (lo que exige al servidor).
 */
object PinLockout {
    const val WIPE_AFTER = 10

    /** Tolerancia ante pequeños ajustes del reloj del teléfono. */
    private const val CLOCK_SLACK_MS = 60_000L

    fun delayAfter(failures: Int): Long = when {
        failures < 3 -> 0
        failures == 3 -> 30_000
        failures == 4 -> 60_000
        failures == 5 -> 5 * 60_000
        failures <= 7 -> 15 * 60_000
        else -> 30 * 60_000
    }

    /** Hasta cuándo está bloqueado; null si se puede intentar. */
    fun lockedUntil(s: LockState, now: Long): Long? = when {
        s.failures == 0 -> null
        // Reloj atrasado a propósito: no se acepta como fin del bloqueo.
        now + CLOCK_SLACK_MS < s.lastAttemptAt -> maxOf(s.lockedUntil, s.lastAttemptAt + delayAfter(s.failures))
        now < s.lockedUntil -> s.lockedUntil
        else -> null
    }

    fun afterFailure(s: LockState, now: Long): LockState {
        val f = s.failures + 1
        return LockState(f, now + delayAfter(f), maxOf(now, s.lastAttemptAt))
    }

    fun mustWipe(s: LockState): Boolean = s.failures >= WIPE_AFTER
}

/** PBKDF2-HMAC-SHA256 con sal propia por perfil. El PIN nunca se guarda. */
object PinHasher {
    const val DEFAULT_ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private val random = SecureRandom()

    fun newSalt(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    fun hash(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** Comparación en tiempo constante. */
    fun matches(pin: String, salt: ByteArray, iterations: Int, expected: ByteArray): Boolean =
        MessageDigest.isEqual(hash(pin, salt, iterations), expected)
}
