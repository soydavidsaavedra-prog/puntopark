package com.estacionamiento.domain

import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.quickaccess.DeviceCipher
import com.estacionamiento.domain.quickaccess.LockState
import com.estacionamiento.domain.quickaccess.PinLockout
import com.estacionamiento.domain.quickaccess.PinPolicy
import com.estacionamiento.domain.quickaccess.ProfileVault
import com.estacionamiento.domain.quickaccess.UnlockResult
import com.estacionamiento.domain.quickaccess.VaultStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** PIN, bloqueo progresivo y el almacén cifrado de perfiles (datos de PRUEBA). */
class QuickAccessTest {
    /** AES-GCM con una clave en memoria, como la del Android Keystore. */
    private class GcmCipher(private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) : DeviceCipher {
        override fun encrypt(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            return iv + c.doFinal(plain)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12)) }
            return c.doFinal(blob, 12, blob.size - 12)
        }
    }

    private class MemoryStorage : VaultStorage {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private var now = 1_700_000_000_000L
    private val storage = MemoryStorage()
    private val cipher = GcmCipher()
    private val vault = ProfileVault(storage, cipher, { now }, iterations = 1_000)

    private val a = "a0000000-0000-4000-8000-0000000000a1"
    private val b = "b0000000-0000-4000-8000-0000000000b2"
    private val sessionA = """{"access_token":"PRUEBA-A","refresh_token":"PRUEBA-RA"}"""
    private val sessionB = """{"access_token":"PRUEBA-B","refresh_token":"PRUEBA-RB"}"""

    private fun enrollBoth() {
        vault.enroll(a, "Ana PRUEBA", StaffRole.EMPLOYEE, sessionA, "4826", mustChangePin = false)
        vault.enroll(b, "Bea PRUEBA", StaffRole.SUPERVISOR, sessionB, "739105", mustChangePin = false)
    }

    @Test
    fun pinPolicyRejectsShortTrivialAndCommonPins() {
        listOf("", "123", "1234567", "12a4", "0000", "1111", "1234", "4321", "345678", "1212", "2580").forEach {
            assertNotNull(it, PinPolicy.problem(it))
        }
        listOf("4826", "73910", "739105").forEach { assertNull(it, PinPolicy.problem(it)) }
        // El mensaje nunca repite el PIN.
        assertFalse(PinPolicy.problem("9999")!!.contains("9999"))
    }

    @Test
    fun theCorrectPinUnlocksOnlyItsOwnProfile() {
        enrollBoth()
        val ok = vault.unlock(a, "4826") as UnlockResult.Ok
        assertEquals(sessionA, ok.sessionJson)
        assertEquals(StaffRole.EMPLOYEE, ok.profile.role)
        // El PIN de A no abre el perfil de B, ni el de B el de A.
        assertTrue(vault.unlock(b, "4826") is UnlockResult.Wrong)
        assertTrue(vault.unlock(a, "739105") is UnlockResult.Wrong)
        assertEquals(sessionB, (vault.unlock(b, "739105") as UnlockResult.Ok).sessionJson)
    }

    @Test
    fun nothingSensitiveIsStoredInClearText() {
        enrollBoth()
        val raw = String(storage.bytes!!, Charsets.ISO_8859_1)
        listOf("PRUEBA-A", "PRUEBA-RA", "Ana PRUEBA", "4826", "739105", a).forEach { assertFalse(it, raw.contains(it)) }
        // Otro teléfono (otra clave) no puede leer el archivo: no ve perfiles.
        assertTrue(ProfileVault(storage, GcmCipher(), { now }, 1_000).profiles().isEmpty())
        // Alterar un byte invalida el archivo entero en vez de aceptar datos cambiados.
        storage.bytes = storage.bytes!!.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertTrue(vault.profiles().isEmpty())
    }

    @Test
    fun failedAttemptsLockProgressivelyAndThenWipeTheStoredSession() {
        enrollBoth()
        repeat(2) { assertEquals(UnlockResult.Wrong(PinLockout.WIPE_AFTER - it - 1, null), vault.unlock(a, "9051")) }
        val third = vault.unlock(a, "9051") as UnlockResult.Wrong
        assertEquals(now + 30_000, third.lockedUntil)
        // Bloqueado: ni el PIN correcto entra hasta que pase el tiempo.
        assertEquals(UnlockResult.Locked(now + 30_000), vault.unlock(a, "4826"))
        // Atrasar el reloj no levanta el bloqueo.
        now -= 10 * 60_000
        assertTrue(vault.unlock(a, "4826") is UnlockResult.Locked)
        now += 10 * 60_000 + 30_000
        assertTrue(vault.unlock(a, "4826") is UnlockResult.Ok)

        // Diez fallos seguidos: se borran la sesión y el PIN de A; B no se ve afectado.
        var r: UnlockResult = UnlockResult.NotFound
        repeat(PinLockout.WIPE_AFTER) {
            PinLockout.lockedUntil(vault.profile(a)!!.lock, now)?.let { until -> now = until }
            r = vault.unlock(a, "9051")
        }
        assertEquals(UnlockResult.Wiped(sessionKept = false), r)
        val pa = vault.profile(a)!!
        assertFalse(pa.hasPin); assertFalse(pa.hasSession)
        assertNull(vault.session(a))
        assertEquals(UnlockResult.NeedsPassword, vault.unlock(a, "4826"))
        assertEquals(sessionB, vault.session(b))
    }

    @Test
    fun lockoutSchedule() {
        assertEquals(listOf(0L, 0L, 0L, 30_000L, 60_000L, 300_000L, 900_000L, 900_000L, 1_800_000L), (0..8).map { PinLockout.delayAfter(it) })
        assertNull(PinLockout.lockedUntil(LockState(), now))
    }

    @Test
    fun anInitialPinFromTheOwnerMustBeChangedAndChangingItResetsFailures() {
        vault.enroll(a, "Ana PRUEBA", StaffRole.EMPLOYEE, sessionA, "4826", mustChangePin = true)
        assertTrue((vault.unlock(a, "4826") as UnlockResult.Ok).profile.mustChangePin)
        vault.unlock(a, "0001")
        vault.setPin(a, "583927")
        val p = vault.profile(a)!!
        assertFalse(p.mustChangePin)
        assertEquals(0, p.lock.failures)
        assertTrue(vault.unlock(a, "4826") is UnlockResult.Wrong)
        assertTrue(vault.unlock(a, "583927") is UnlockResult.Ok)
    }

    @Test
    fun aProfileWithoutPinNeedsThePasswordAndRotatedSessionsAreKept() {
        vault.enroll(a, "Dueño PRUEBA", StaffRole.OWNER, sessionA, null, mustChangePin = true)
        assertEquals(UnlockResult.NeedsPassword, vault.unlock(a, "4826"))
        assertFalse(vault.profile(a)!!.mustChangePin)
        vault.saveSession(a, sessionB)
        assertTrue(vault.renew(a, "Dueño PRUEBA", StaffRole.OWNER, sessionB))
        assertFalse(vault.renew(b, "Nadie", StaffRole.EMPLOYEE, sessionB))
        assertEquals(mapOf(a to sessionB), vault.sessions())
        vault.updateProfile(a, "Dueño PRUEBA 2", StaffRole.OWNER)
        assertEquals("Dueño PRUEBA 2", vault.profiles().single().displayName)
        vault.remove(a)
        assertTrue(vault.profiles().isEmpty())
        assertEquals(UnlockResult.NotFound, vault.unlock(a, "4826"))
    }

    @Test
    fun theTenthFailureKeepsTheSessionOfSomeoneWithUnsentOperations() {
        enrollBoth()
        var r: UnlockResult = UnlockResult.NotFound
        repeat(PinLockout.WIPE_AFTER) {
            PinLockout.lockedUntil(vault.profile(a)!!.lock, now)?.let { until -> now = until }
            r = vault.unlock(a, "9051", keepSessionOnWipe = true)
        }
        assertEquals(UnlockResult.Wiped(sessionKept = true), r)
        // El PIN ya no sirve: hay que entrar con contraseña, pero la sesión sigue para enviar.
        assertEquals(UnlockResult.NeedsPassword, vault.unlock(a, "4826"))
        assertFalse(vault.profile(a)!!.hasPin)
        assertEquals(sessionA, vault.sessions()[a])
    }

    @Test
    fun aProfileKeptForSendingCannotEnterButItsSessionStillSends() {
        enrollBoth()
        assertTrue(vault.keepForSending(a))
        // Fuera de la selección y sin PIN: ni el PIN correcto lo abre ni se le puede poner otro.
        assertEquals(listOf(b), vault.profiles().map { it.userId })
        assertEquals(UnlockResult.NotFound, vault.unlock(a, "4826"))
        assertTrue(runCatching { vault.setPin(a, "583927") }.isFailure)
        assertEquals(setOf(a), vault.sendOnlyIds())
        assertEquals(sessionA, vault.sessions()[a])
        // Sobrevive a releer el archivo.
        val reread = ProfileVault(storage, cipher, { now }, 1_000)
        assertEquals(setOf(a), reread.sendOnlyIds())
        // Volver a entrar con correo y contraseña lo habilita de nuevo.
        vault.enroll(a, "Ana PRUEBA", StaffRole.EMPLOYEE, sessionA, "4826", mustChangePin = false)
        assertTrue(vault.sendOnlyIds().isEmpty())
        assertTrue(vault.unlock(a, "4826") is UnlockResult.Ok)
        // Sin sesión no hay nada que conservar.
        vault.remove(b)
        assertFalse(vault.keepForSending(b))
    }

    @Test
    fun filesWrittenByThePreviousVersionAreStillRead() {
        // Línea con el formato v1 (12 campos, sin «solo envío»), cifrada como en el teléfono.
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        fun e(v: String) = enc.encodeToString(v.toByteArray())
        val v1 = listOf("v1", e(a), e("Ana PRUEBA"), "EMPLOYEE", "false", "0", "0", "0", e(sessionA), "-", "-", "1000").joinToString("|")
        storage.write(cipher.encrypt(v1.toByteArray()))
        val p = vault.profiles().single()
        assertEquals(a, p.userId)
        assertFalse(p.sendOnly)
        assertEquals(sessionA, vault.session(a))
    }
}
