package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.PaymentMethodEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.app.data.db.TariffVersionEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.config.ConfigPlan
import com.estacionamiento.domain.config.ServerConfig
import com.estacionamiento.domain.config.ServerConfigRules
import com.estacionamiento.domain.config.ServerTariff
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.TariffRules
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import com.estacionamiento.domain.tariff.TariffTier

/** Última configuración del servidor aplicada en este teléfono. */
data class AppliedConfig(val fingerprint: String, val appliedAt: Long)

/**
 * Aplica la configuración descargada del servidor (tarifas y métodos de pago).
 *
 * - Todo o nada: se aplica dentro de una sola transacción; si algo falla, el teléfono
 *   sigue exactamente con la configuración que tenía.
 * - Cada fila local recuerda de qué fila del servidor vino (`remoteUuid`). Un cambio de
 *   parámetros crea una versión local nueva, igual que una edición a mano: las estancias
 *   abiertas conservan la instantánea con la que entraron.
 * - Lo que solo existe en el teléfono (tarifas o métodos creados a mano, tipo de vehículo,
 *   cargo inicial y mínimo de cada tarifa) no se toca.
 */
class ConfigRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val tariffs = db.tariffDao()
    private val methods = db.paymentMethodDao()
    private val settings = db.settingDao()

    suspend fun lastApplied(): AppliedConfig? {
        val fp = settings.getValue(KEY_FINGERPRINT)?.takeIf { it.isNotBlank() } ?: return null
        return AppliedConfig(fp, settings.getValue(KEY_APPLIED_AT)?.toLongOrNull() ?: 0)
    }

    suspend fun apply(config: ServerConfig, currencyCode: String): AppResult<ConfigPlan> {
        db.permissionError(Permission.DOWNLOAD_CONFIG)?.let { return it.err() }
        ServerConfigRules.currencyError(currencyCode)?.let { return AppError.Validation(it).err() }
        return storageCall("No se pudo aplicar la configuración; se mantiene la anterior") {
            try {
                applyInTransaction(config)
            } catch (e: ConfigRejected) {
                // La excepción revierte la transacción: no queda nada a medias.
                AppError.Conflict(e.message.orEmpty()).err()
            }
        }
    }

    private suspend fun applyInTransaction(config: ServerConfig): AppResult<ConfigPlan> =
        db.withTransaction<AppResult<ConfigPlan>> {
            val now = time.nowMillis()
            val localTariffs = tariffs.getAll()
            val applied = localTariffs.mapNotNull { t -> t.remoteUuid?.let { r -> t.remoteVersion?.let { r to it } } }.toMap()
            ServerConfigRules.staleError(config, applied)?.let { return@withTransaction AppError.Conflict(it).err() }

            var newT = 0; var updT = 0; var sameT = 0; var newM = 0; var updM = 0
            val linkedNow = mutableSetOf<Long>()
            for (st in config.tariffs) {
                // Una tarifa creada en el teléfono con el mismo nombre (p. ej. la «General» de la carga
                // inicial) se vincula en vez de duplicarse: conserva su modalidad rápida y su historial.
                val local = localTariffs.firstOrNull { it.remoteUuid == st.remoteId }
                    ?: localTariffs.firstOrNull { it.remoteUuid == null && it.id !in linkedNow && sameName(it.name, st.name) }
                local?.let { linkedNow += it.id }
                if (local == null) {
                    // Una tarifa nueva que se llama como una modalidad rápida libre la toma (botón General).
                    val mode = quickModeByName(st.name)?.takeIf { qm -> localTariffs.none { it.quickMode == qm } }
                    val id = tariffs.insert(st.toNewEntity(now).copy(quickMode = mode))
                    recordVersion(tariffs.getById(id)!!, now)
                    newT++
                } else {
                    val updated = local.withServer(st)
                    if (updated.copy(remoteVersion = local.remoteVersion, remoteUuid = local.remoteUuid) == local) {
                        // Mismos parámetros: solo se anota de qué fila y versión del servidor viene.
                        if (local.remoteUuid != st.remoteId || local.remoteVersion != st.version) {
                            tariffs.update(local.copy(remoteUuid = st.remoteId, remoteVersion = st.version))
                        }
                        sameT++
                    } else {
                        val next = updated.copy(version = local.version + 1, updatedAt = now)
                        tariffs.update(next)
                        recordVersion(next, now)
                        updT++
                    }
                }
            }
            // Mismas reglas que una edición a mano: sin vigencias superpuestas por tipo de vehículo.
            val entities = tariffs.getAll()
            fun TariffEntity.candidate() = TariffCandidate(id, name, vehicleTypeId, Validity(validFrom, validTo), active, quickMode)
            val all = entities.map { it.candidate() }
            entities.filter { it.remoteUuid != null }.firstNotNullOfOrNull { TariffRules.overlapError(it.candidate(), all) }?.let {
                throw ConfigRejected("La configuración del servidor choca con una tarifa del teléfono: $it.")
            }

            val localMethods = methods.getAll()
            for (sm in config.paymentMethods) {
                val linked = localMethods.firstOrNull { it.remoteUuid == sm.remoteId }
                // Un método creado a mano con el mismo nombre se vincula en vez de duplicarse.
                val sameName = localMethods.firstOrNull { it.remoteUuid == null && it.name.equals(sm.name, ignoreCase = true) }
                val target = linked ?: sameName
                if (target == null) {
                    methods.insert(
                        PaymentMethodEntity(
                            name = sm.name, active = sm.active, sortOrder = sm.sortOrder, createdAt = now,
                            kind = sm.kind, remoteUuid = sm.remoteId,
                        )
                    )
                    newM++
                } else {
                    val next = target.copy(name = sm.name, active = sm.active, sortOrder = sm.sortOrder, kind = sm.kind, remoteUuid = sm.remoteId)
                    if (next != target) { methods.update(next); updM++ }
                }
            }

            val plan = ConfigPlan(newT, updT, sameT, newM, updM)
            settings.upsertAll(
                listOf(
                    SettingEntity(KEY_FINGERPRINT, config.fingerprint, now),
                    SettingEntity(KEY_APPLIED_AT, now.toString(), now),
                )
            )
            db.operationLogDao().insert(
                OperationLogEntity(
                    type = OperationType.CONFIG_DOWNLOADED, stayId = null, paymentId = null, at = now,
                    details = "huella=${config.fingerprint.take(16)};tarifas_nuevas=$newT;tarifas_cambiadas=$updT;" +
                        "tarifas_iguales=$sameT;metodos_nuevos=$newM;metodos_cambiados=$updM",
                )
            )
            plan.ok()
        }

    /** Registra que una descarga falló, sin cambiar nada más. */
    suspend fun recordFailure(reason: String) {
        db.operationLogDao().insert(
            OperationLogEntity(
                type = OperationType.CONFIG_DOWNLOADED, stayId = null, paymentId = null, at = time.nowMillis(),
                details = "rechazada;motivo=${reason.take(200)}",
            )
        )
    }

    private fun ServerTariff.toNewEntity(now: Long) = TariffEntity(
        name = name, mode = params.mode, unitPriceMinor = params.unitPrice.minor,
        unitMinutes = params.unitMinutes, fractionMinutes = params.fractionMinutes,
        graceMinutes = params.graceMinutes, graceMode = params.graceMode,
        maxAmountMinor = params.maxAmount?.minor, maxWindowMinutes = params.maxWindowMinutes,
        roundingStep = params.roundingStep, rounding = params.rounding,
        validFrom = validFrom, validTo = validTo, active = active, version = 1,
        createdAt = now, updatedAt = now, remoteUuid = remoteId, remoteVersion = version,
        tiers = params.tiers.takeIf { it.isNotEmpty() }?.let(TariffTier::format),
    )

    /** Campos que vienen del servidor; los exclusivos del teléfono se conservan. */
    private fun TariffEntity.withServer(st: ServerTariff) = copy(
        name = st.name, mode = st.params.mode, unitPriceMinor = st.params.unitPrice.minor,
        unitMinutes = st.params.unitMinutes, fractionMinutes = st.params.fractionMinutes,
        graceMinutes = st.params.graceMinutes, graceMode = st.params.graceMode,
        maxAmountMinor = st.params.maxAmount?.minor, maxWindowMinutes = st.params.maxWindowMinutes,
        roundingStep = st.params.roundingStep, rounding = st.params.rounding,
        validFrom = st.validFrom, validTo = st.validTo, active = st.active, remoteVersion = st.version,
        remoteUuid = st.remoteId, tiers = st.params.tiers.takeIf { it.isNotEmpty() }?.let(TariffTier::format),
    )

    private fun quickModeByName(name: String): TariffQuickMode? = when {
        sameName(name, ConfirmedDefaults.GENERAL.name) -> TariffQuickMode.GENERAL
        sameName(name, ConfirmedDefaults.TRUCK.name) -> TariffQuickMode.TRUCK
        sameName(name, ConfirmedDefaults.DAILY.name) -> TariffQuickMode.DAILY
        else -> null
    }

    /** Mismo nombre sin distinguir mayúsculas, tildes ni espacios sobrantes. */
    private fun sameName(a: String, b: String): Boolean = fold(a) == fold(b)

    private fun fold(s: String) =
        java.text.Normalizer.normalize(s.trim(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").lowercase()

    private suspend fun recordVersion(t: TariffEntity, now: Long) {
        tariffs.insertVersion(
            TariffVersionEntity(
                tariffId = t.id, version = t.version, snapshot = TariffSnapshotCodec.encode(t.toParams()),
                validFrom = t.validFrom, validTo = t.validTo, createdAt = now,
            )
        )
    }

    private class ConfigRejected(message: String) : Exception(message)

    companion object {
        const val KEY_FINGERPRINT = "server_config_fingerprint"
        const val KEY_APPLIED_AT = "server_config_applied_at"
    }
}
