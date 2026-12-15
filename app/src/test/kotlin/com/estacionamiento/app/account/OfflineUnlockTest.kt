package com.estacionamiento.app.account

import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.quickaccess.DeviceCipher
import com.estacionamiento.domain.quickaccess.ProfileVault
import com.estacionamiento.domain.quickaccess.VaultStorage
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.ServerSocket
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.time.Duration.Companion.hours

/**
 * Sin internet la app quedaba pegada al ingresar el PIN: la sesión guardada estaba vencida y
 * supabase-kt la intentaba renovar dentro del desbloqueo, reintentando cada 10 s para siempre.
 * Aquí el servidor no existe (puerto cerrado), como un teléfono sin conexión.
 */
@RunWith(RobolectricTestRunner::class)
class OfflineUnlockTest {
    private class MemoryStorage : VaultStorage {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private class GcmCipher : DeviceCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            return iv + Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }.doFinal(plain)
        }
        override fun decrypt(blob: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12)) }
                .doFinal(blob, 12, blob.size - 12)
    }

    private val closedPort = ServerSocket(0).use { it.localPort }
    private val vault = ProfileVault(MemoryStorage(), GcmCipher(), { System.currentTimeMillis() }, iterations = 1_000)
    private val gateway = SupabaseAccountGateway(
        AccountConfig("http://127.0.0.1:$closedPort", "sb_publishable_test"), vault, androidPlatform = false,
    )

    private fun sessionJson(expiresAt: kotlinx.datetime.Instant) = encodeSession(
        UserSession(accessToken = "a", refreshToken = "r", expiresIn = 3600, tokenType = "bearer", expiresAt = expiresAt),
    )

    @Test
    fun unlockingWithAnExpiredSessionAndNoInternetDoesNotHang() = runBlocking {
        val json = sessionJson(Clock.System.now() - 2.hours)
        vault.enroll("u1", "Ana", StaffRole.EMPLOYEE, json, "4827", mustChangePin = false)
        withTimeout(3_000) { gateway.activate("u1", json) }
        // Vencida y sin red: no se envía nada (el servidor respondería 401), pero no se traba.
        assertFalse(gateway.sessionUsable())
        assertFalse(withTimeout(3_000) { gateway.syncTransport("prueba").hasSession() })
        // Cambiar de persona tampoco espera a la red.
        withTimeout(3_000) { gateway.deactivate() }
    }

    @Test
    fun aValidSessionIsUsableRightAway() = runBlocking {
        val json = sessionJson(Clock.System.now() + 1.hours)
        withTimeout(3_000) { gateway.activate("u2", json) }
        assertTrue(gateway.sessionUsable())
        assertTrue(gateway.syncTransport("prueba").hasSession())
        gateway.deactivate()
        assertFalse(gateway.sessionUsable())
    }
}
