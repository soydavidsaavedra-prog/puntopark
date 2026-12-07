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

    private suspend fun fail(message: String): Pair<String, Boolean> {
        runCatching { repository.recordFailure(message) }
        return message to false
    }
}
