package com.estacionamiento.core

/**
 * Errores esperados de la aplicación. Los mensajes están pensados para el
 * operador; [technical] guarda el detalle para el registro de diagnóstico.
 */
sealed class AppError(open val message: String, open val technical: String? = null) {
    data class Validation(override val message: String) : AppError(message)
    data class NotFound(override val message: String) : AppError(message)
    data class Conflict(override val message: String) : AppError(message)
    data class Storage(override val message: String, override val technical: String?) : AppError(message, technical)
    data class Device(override val message: String, override val technical: String?) : AppError(message, technical)
    data class Unexpected(override val message: String, override val technical: String?) : AppError(message, technical)
}

sealed class AppResult<out T> {
    data class Ok<T>(val value: T) : AppResult<T>()
    data class Err(val error: AppError) : AppResult<Nothing>()

    inline fun <R> map(transform: (T) -> R): AppResult<R> = when (this) {
        is Ok -> Ok(transform(value))
        is Err -> this
    }

    fun getOrNull(): T? = (this as? Ok)?.value
    fun errorOrNull(): AppError? = (this as? Err)?.error
}

fun <T> T.ok(): AppResult<T> = AppResult.Ok(this)
fun AppError.err(): AppResult<Nothing> = AppResult.Err(this)
