package com.estacionamiento.domain.quickaccess

import com.estacionamiento.domain.access.StaffRole
import java.util.Base64

/** Cifrado ligado al teléfono. En Android es una clave AES del Android Keystore que no se puede exportar. */
interface DeviceCipher {
    fun encrypt(plain: ByteArray): ByteArray

    /** Lanza si el contenido no se puede descifrar o fue alterado. */
    fun decrypt(blob: ByteArray): ByteArray
}

/** Dónde se guarda el archivo cifrado (en Android, `noBackupFilesDir`). */
interface VaultStorage {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

/** Lo que la pantalla de selección puede mostrar de un perfil: sin correo, sesión ni PIN. */
data class VaultProfile(
    val userId: String,
    val displayName: String,
    val role: StaffRole,
    /** Tiene PIN en este teléfono. Sin PIN se entra con correo y contraseña. */
    val hasPin: Boolean,
    /** Tiene una sesión de Supabase guardada. Sin ella hay que ingresar con correo y contraseña. */
    val hasSession: Boolean,
    /** El PIN lo puso el dueño: la persona debe cambiarlo al entrar. */
    val mustChangePin: Boolean,
    val lock: LockState,
    /**
     * Ya no entra en este teléfono (se quitó, se desactivó), pero su sesión se conserva solo
     * para enviar sus operaciones pendientes. No aparece en la selección de perfil.
     */
    val sendOnly: Boolean = false,
)

sealed interface UnlockResult {
    data class Ok(val profile: VaultProfile, val sessionJson: String) : UnlockResult
    /** PIN incorrecto. [lockedUntil] = bloqueo que empieza ahora, si corresponde. */
    data class Wrong(val attemptsBeforeWipe: Int, val lockedUntil: Long?) : UnlockResult
    data class Locked(val until: Long) : UnlockResult
    /**
     * Demasiados fallos: se borró el PIN de este perfil. [sessionKept] = su sesión se conservó
     * porque tiene operaciones sin enviar (solo para enviarlas; para entrar pide contraseña).
     */
    data class Wiped(val sessionKept: Boolean) : UnlockResult
    /** El perfil no tiene PIN o sesión en este teléfono: correo y contraseña. */
    data object NeedsPassword : UnlockResult
    data object NotFound : UnlockResult
}

/**
 * Perfiles habilitados en este teléfono, en un único archivo cifrado con [DeviceCipher].
 *
 * Cada perfil guarda la sesión de Supabase **de esa misma persona** (obtenida con su correo
 * y contraseña) y la huella PBKDF2 de su PIN. El PIN solo libera esa sesión: un PIN nunca
 * abre otro perfil y no hay PIN compartido. Lo que la persona puede hacer lo sigue
 * decidiendo el servidor con esa sesión (RLS y la ingesta), no este archivo.
 *
 * Las llamadas son bloqueantes (PBKDF2): llamarlas fuera del hilo principal.
 */
class ProfileVault(
    private val storage: VaultStorage,
    private val cipher: DeviceCipher,
    private val now: () -> Long,
    private val iterations: Int = PinHasher.DEFAULT_ITERATIONS,
) {
    private val lock = Any()

    internal data class Entry(
        val userId: String,
        val displayName: String,
        val role: StaffRole,
        val mustChangePin: Boolean,
        val lock: LockState,
        val sessionJson: String?,
        val salt: ByteArray?,
        val hash: ByteArray?,
        val iterations: Int,
        val sendOnly: Boolean = false,
    ) {
        fun profile() = VaultProfile(userId, displayName, role, hash != null, sessionJson != null, mustChangePin, lock, sendOnly)
    }

    /** Perfiles que pueden entrar en este teléfono (sin los que solo envían su cola). */
    fun profiles(): List<VaultProfile> = synchronized(lock) {
        load().values.filter { !it.sendOnly }.map { it.profile() }
            .sortedWith(compareBy({ -it.role.ordinal }, { it.displayName.lowercase() }))
    }

    fun profile(userId: String): VaultProfile? = synchronized(lock) { load()[userId]?.profile() }

    /** Perfiles que ya no entran y conservan su sesión solo para enviar sus operaciones. */
    fun sendOnlyIds(): Set<String> = synchronized(lock) { load().values.filter { it.sendOnly }.map { it.userId }.toSet() }

    /**
     * Habilita (o vuelve a habilitar) un perfil con la sesión recién obtenida con correo y
     * contraseña. [pin] null = sin PIN: entrará con correo y contraseña. Reinicia los fallos.
     */
    fun enroll(userId: String, displayName: String, role: StaffRole, sessionJson: String, pin: String?, mustChangePin: Boolean) {
        pin?.let { p -> PinPolicy.problem(p)?.let { throw IllegalArgumentException(it) } }
        val salt = pin?.let { PinHasher.newSalt() }
        val hash = pin?.let { PinHasher.hash(it, salt!!, iterations) }
        synchronized(lock) {
            val all = load()
            all[userId] = Entry(userId, displayName, role, pin != null && mustChangePin, LockState(), sessionJson, salt, hash, iterations)
            save(all)
        }
    }

    /**
     * [keepSessionOnWipe]: si el décimo fallo borra el PIN, conserva la sesión (la persona tiene
     * operaciones sin enviar). Para volver a entrar igual hace falta correo y contraseña.
     */
    fun unlock(userId: String, pin: String, keepSessionOnWipe: Boolean = false): UnlockResult = synchronized(lock) {
        val all = load()
        val e = all[userId]?.takeIf { !it.sendOnly } ?: return UnlockResult.NotFound
        if (e.hash == null || e.salt == null || e.sessionJson == null) return UnlockResult.NeedsPassword
        val t = now()
        PinLockout.lockedUntil(e.lock, t)?.let { return UnlockResult.Locked(it) }
        // Un PIN mal formado cuenta como intento fallido igual que uno incorrecto.
        val ok = pin.length in PinPolicy.MIN_LENGTH..PinPolicy.MAX_LENGTH && PinHasher.matches(pin, e.salt, e.iterations, e.hash)
        if (ok) {
            val updated = e.copy(lock = LockState())
            all[userId] = updated
            save(all)
            return UnlockResult.Ok(updated.profile(), e.sessionJson)
        }
        val failed = PinLockout.afterFailure(e.lock, t)
        if (PinLockout.mustWipe(failed)) {
            val keep = keepSessionOnWipe && e.sessionJson != null
            all[userId] = e.copy(lock = LockState(), sessionJson = e.sessionJson.takeIf { keep }, salt = null, hash = null, mustChangePin = false)
            save(all)
            return UnlockResult.Wiped(keep)
        }
        all[userId] = e.copy(lock = failed)
        save(all)
        UnlockResult.Wrong(PinLockout.WIPE_AFTER - failed.failures, PinLockout.lockedUntil(failed, t))
    }

    /**
     * Nueva sesión tras entrar con correo y contraseña, conservando el PIN que ya tenía.
     * Reinicia los fallos: el servidor acaba de comprobar la identidad. false si no estaba habilitado.
     */
    fun renew(userId: String, displayName: String, role: StaffRole, sessionJson: String): Boolean = synchronized(lock) {
        val all = load()
        val e = all[userId] ?: return false
        all[userId] = e.copy(displayName = displayName, role = role, sessionJson = sessionJson, lock = LockState(), sendOnly = false)
        save(all)
        true
    }

    /** Cambia el PIN. Solo se llama con la identidad ya comprobada (PIN vigente o correo y contraseña). */
    fun setPin(userId: String, pin: String) {
        PinPolicy.problem(pin)?.let { throw IllegalArgumentException(it) }
        val salt = PinHasher.newSalt()
        val hash = PinHasher.hash(pin, salt, iterations)
        synchronized(lock) {
            val all = load()
            val e = all[userId]?.takeIf { !it.sendOnly } ?: throw IllegalStateException("Perfil no habilitado en este teléfono")
            all[userId] = e.copy(salt = salt, hash = hash, iterations = iterations, mustChangePin = false, lock = LockState())
            save(all)
        }
    }

    /** Guarda la sesión renovada por Supabase (los tokens rotan). */
    fun saveSession(userId: String, sessionJson: String) = synchronized(lock) {
        val all = load()
        val e = all[userId] ?: return
        if (e.sessionJson == sessionJson) return
        all[userId] = e.copy(sessionJson = sessionJson)
        save(all)
    }

    fun session(userId: String): String? = synchronized(lock) { load()[userId]?.sessionJson }

    /** Sesiones guardadas, para enviar las operaciones de cada persona con su propia sesión. */
    fun sessions(): Map<String, String> = synchronized(lock) {
        load().values.mapNotNull { e -> e.sessionJson?.let { e.userId to it } }.toMap()
    }

    /** Nombre y rol según el servidor. */
    fun updateProfile(userId: String, displayName: String, role: StaffRole) = synchronized(lock) {
        val all = load()
        val e = all[userId] ?: return
        if (e.displayName == displayName && e.role == role) return
        all[userId] = e.copy(displayName = displayName, role = role)
        save(all)
    }

    /**
     * El perfil deja de entrar en este teléfono (sin PIN y fuera de la selección), pero su sesión
     * se conserva para enviar sus operaciones pendientes. false si no tenía sesión que conservar.
     */
    fun keepForSending(userId: String): Boolean = synchronized(lock) {
        val all = load()
        val e = all[userId]?.takeIf { it.sessionJson != null } ?: return false
        all[userId] = e.copy(sendOnly = true, salt = null, hash = null, mustChangePin = false, lock = LockState())
        save(all)
        true
    }

    /** Quita el perfil de este teléfono (sesión y PIN). No toca la cuenta ni su historial. */
    fun remove(userId: String) = synchronized(lock) {
        val all = load()
        if (all.remove(userId) != null) save(all)
    }

    private fun load(): MutableMap<String, Entry> {
        val blob = storage.read() ?: return linkedMapOf()
        // Clave perdida (reinstalación) o archivo alterado: se parte de cero, sin perfiles.
        val plain = runCatching { cipher.decrypt(blob) }.getOrNull() ?: return linkedMapOf()
        return VaultCodec.decode(String(plain, Charsets.UTF_8)).associateByTo(linkedMapOf()) { it.userId }
    }

    private fun save(all: Map<String, Entry>) {
        storage.write(cipher.encrypt(VaultCodec.encode(all.values).toByteArray(Charsets.UTF_8)))
    }
}

/** Una línea por perfil; cada campo en Base64 para que ningún separador se cuele. */
internal object VaultCodec {
    private const val VERSION = "v2"

    /** Formato anterior, sin [ProfileVault.Entry.sendOnly]; se sigue leyendo. */
    private const val V1 = "v1"
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()

    private fun s(v: String?) = if (v == null) "-" else enc.encodeToString(v.toByteArray(Charsets.UTF_8))
    private fun b(v: ByteArray?) = if (v == null) "-" else enc.encodeToString(v)
    private fun rs(v: String) = if (v == "-") null else String(dec.decode(v), Charsets.UTF_8)
    private fun rb(v: String) = if (v == "-") null else dec.decode(v)

    fun encode(entries: Collection<ProfileVault.Entry>): String = entries.joinToString("\n") { e ->
        listOf(
            VERSION, s(e.userId), s(e.displayName), e.role.name, e.mustChangePin.toString(),
            e.lock.failures.toString(), e.lock.lockedUntil.toString(), e.lock.lastAttemptAt.toString(),
            s(e.sessionJson), b(e.salt), b(e.hash), e.iterations.toString(), e.sendOnly.toString(),
        ).joinToString("|")
    }

    fun decode(text: String): List<ProfileVault.Entry> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        runCatching {
            val f = line.split('|')
            require((f.size == 12 && f[0] == V1) || (f.size == 13 && f[0] == VERSION))
            ProfileVault.Entry(
                userId = rs(f[1])!!, displayName = rs(f[2]).orEmpty(), role = StaffRole.valueOf(f[3]),
                mustChangePin = f[4].toBooleanStrict(),
                lock = LockState(f[5].toInt(), f[6].toLong(), f[7].toLong()),
                sessionJson = rs(f[8]), salt = rb(f[9]), hash = rb(f[10]), iterations = f[11].toInt(),
                sendOnly = f.size == 13 && f[12].toBooleanStrict(),
            )
        }.getOrNull()
    }
}
