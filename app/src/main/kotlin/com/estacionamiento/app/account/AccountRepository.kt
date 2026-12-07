package com.estacionamiento.app.account

/** Operaciones de cuenta contra el servidor. Separado para probar la lógica sin red. */
interface AccountGateway {
    /** Espera a que se cargue la sesión guardada y devuelve el usuario, o null si no hay sesión. */
    suspend fun restoreSession(): AccountUser?
    suspend fun signIn(email: String, password: String): AccountUser
    suspend fun signOut()
    /** JSON (arreglo) de `public.profile` filtrado por el propio id. */
    suspend fun fetchOwnProfileJson(userId: String): String
}

sealed interface AccountResult<out T> {
    data class Ok<T>(val value: T) : AccountResult<T>
    data class Failed(val error: AccountError) : AccountResult<Nothing>
}

/**
 * Casos de uso de la cuenta del dueño. Valida antes de llamar al servidor y
 * traduce cualquier falla a un [AccountError]; nunca deja escapar excepciones
 * hacia la interfaz, para que un problema de red no afecte al resto de la app.
 */
class AccountRepository(private val gateway: AccountGateway) {

    suspend fun restoreSession(): AccountResult<AccountUser?> = call { gateway.restoreSession() }

    suspend fun signIn(email: String, password: String): AccountResult<AccountUser> =
        call { gateway.signIn(AccountRules.normalizeEmail(email), password) }

    /** Cierra la sesión. Si no hay red, igual la borra del teléfono (lo hace el gateway). */
    suspend fun signOut(): AccountResult<Unit> = call { gateway.signOut() }

    /** El rol siempre se lee del servidor; nunca se guarda ni se deduce en el teléfono. */
    suspend fun checkRole(user: AccountUser): RoleCheck =
        when (val r = call { gateway.fetchOwnProfileJson(user.id) }) {
            is AccountResult.Ok -> parseOwnProfile(r.value)
            is AccountResult.Failed -> RoleCheck.Unavailable(r.error.message)
        }

    private suspend fun <T> call(block: suspend () -> T): AccountResult<T> = try {
        AccountResult.Ok(block())
    } catch (e: AccountException) {
        AccountResult.Failed(e.error)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        AccountResult.Failed(AccountError.UNKNOWN)
    }
}
