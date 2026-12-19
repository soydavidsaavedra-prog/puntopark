package com.estacionamiento.app.feature.account

import com.estacionamiento.app.account.AccountException
import com.estacionamiento.app.account.ConfigGateway
import com.estacionamiento.app.data.repository.ConfigRepository
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.core.AppResult
import com.estacionamiento.domain.config.ServerConfigException
import com.estacionamiento.domain.config.ServerConfigParser
import kotlinx.coroutines.CancellationException

/**
 * Descarga → validación completa → aplicación en una transacción. Cualquier falla deja
 * la configuración del teléfono como estaba y queda en la auditoría.
 * Devuelve el texto para la pantalla y si terminó bien.
 */
class ConfigDownload(
    private val gateway: ConfigGateway,
    private val repository: ConfigRepository,
    private val settings: SettingsRepository,
) {
    suspend fun run(): Pair<String, Boolean> {
        val currency = settings.current().currency
        val json = try {
            gateway.fetchConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AccountException) {
            return fail("No se pudo descargar: ${e.error.message}")
        } catch (e: Exception) {
            return fail("No se pudo descargar la configuración. Se mantiene la actual.")
        }
        val config = try {
            ServerConfigParser.parse(json.tariffs, json.versions, json.methods)
        } catch (e: ServerConfigException) {
            return fail("${e.message} Se mantiene la configuración actual.")
        }
        val previous = repository.lastApplied()
        return when (val r = repository.apply(config, currency.code)) {
            is AppResult.Ok -> {
                val p = r.value
                val text = if (p.isEmpty && previous?.fingerprint == config.fingerprint) {
                    "La configuración ya estaba al día."
                } else {
                    "Configuración aplicada: ${p.newTariffs} tarifas nuevas, ${p.updatedTariffs} actualizadas, " +
                        "${p.unchangedTariffs} sin cambios; ${p.newMethods} métodos de pago nuevos y ${p.updatedMethods} actualizados."
                }
                text to true
            }
            is AppResult.Err -> fail(r.error.message)
        }
    }

    /**
     * Descarga automática (tras cada envío al servidor, como mucho una vez cada
     * [AUTO_INTERVAL_MS]). Sin sesión, sin red o sin cuenta verificada no hace nada ni deja
     * rastro: se intenta de nuevo en la próxima pasada. Un rechazo de la configuración queda
     * en la auditoría una sola vez por motivo, no en cada intento.
     */
    suspend fun runAutomatic(nowMillis: Long) {
        if (nowMillis - lastAutoAttempt < AUTO_INTERVAL_MS && lastAutoAttempt != 0L) return
        lastAutoAttempt = nowMillis
        val currency = settings.current().currency
        val json = try {
            gateway.fetchConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        val config = try {
            ServerConfigParser.parse(json.tariffs, json.versions, json.methods)
        } catch (e: ServerConfigException) {
            autoFailure("${e.message} Se mantiene la configuración actual.")
            return
        }
        // Ya aplicada: nada que hacer (ni siquiera una línea en la auditoría).
        if (repository.lastApplied()?.fingerprint == config.fingerprint) return
        when (val r = repository.apply(config, currency.code)) {
            is AppResult.Ok -> lastAutoFailure = null
            is AppResult.Err -> autoFailure(r.error.message)
        }
    }

    private suspend fun autoFailure(message: String) {
        if (message == lastAutoFailure) return
        lastAutoFailure = message
        runCatching { repository.recordFailure("automática: $message") }
    }

    @Volatile private var lastAutoAttempt = 0L
    @Volatile private var lastAutoFailure: String? = null

    private suspend fun fail(message: String): Pair<String, Boolean> {
        runCatching { repository.recordFailure(message) }
        return message to false
    }

    companion object {
        /** Cada cuánto, como máximo, se revisa sola la configuración del servidor. */
        const val AUTO_INTERVAL_MS = 2 * 60 * 1000L
    }
}
