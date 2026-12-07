package com.estacionamiento.app.account.quick

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.estacionamiento.domain.quickaccess.DeviceCipher
import com.estacionamiento.domain.quickaccess.VaultStorage
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM con una clave del Android Keystore: no sale del teléfono ni se copia en
 * respaldos. Si la clave se pierde (reinstalación), el archivo deja de leerse y cada
 * persona vuelve a entrar con su correo y contraseña.
 */
class KeystoreCipher(private val alias: String = ALIAS) : DeviceCipher {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val iv = c.iv
        require(iv.size == IV_BYTES)
        return iv + c.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES)
        val c = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, IV_BYTES)) }
        return c.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        const val ALIAS = "perfiles_v1"
    }
}

/** Archivo en `noBackupFilesDir` (fuera de los respaldos), escrito de forma atómica. */
class FileVaultStorage(private val file: File) : VaultStorage {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "perfiles.bin"))

    override fun read(): ByteArray? = file.takeIf { it.exists() }?.readBytes()

    override fun write(bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "No se pudo guardar el archivo de perfiles" }
        }
    }
}
