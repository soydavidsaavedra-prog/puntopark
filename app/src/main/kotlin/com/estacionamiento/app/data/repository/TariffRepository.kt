package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.app.data.db.TariffVersionEntity
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.TariffRules
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import com.estacionamiento.domain.tariff.TariffTier
import kotlinx.coroutines.flow.Flow

/**
 * Tarifas. Editar una tarifa incrementa su versión; las estancias guardan la
 * instantánea de la versión vigente al entrar, así que los cambios solo afectan
 * a ingresos posteriores. Las tarifas no se borran: se desactivan.
 */
class TariffRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val dao = db.tariffDao()

    val all: Flow<List<TariffEntity>> = dao.observeAll()
    val active: Flow<List<TariffEntity>> = dao.observeActive()

    fun observe(id: Long): Flow<TariffEntity?> = dao.observeById(id)

    fun versions(id: Long): Flow<List<TariffVersionEntity>> = dao.observeVersions(id)

    /**
     * Crea ([existingId] null) o edita una tarifa. Devuelve su id. Cada versión
     * queda en `tariff_version`. Dos tarifas activas del mismo tipo de vehículo
     * no pueden tener vigencias superpuestas. [validFrom] null = desde ahora
     * (al crear) o sin cambio (al editar).
     */
    suspend fun save(existingId: Long?, params: TariffParams, validFrom: Long? = null, validTo: Long? = null): AppResult<Long> {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return it.err() }
        params.validationError()?.let { return AppError.Validation(it).err() }
        return storageCall("No se pudo guardar la tarifa") {
            db.withTransaction<AppResult<Long>> {
                val now = time.nowMillis()
                val old = existingId?.let { dao.getById(it) ?: return@withTransaction AppError.NotFound("La tarifa no existe").err() }
                val from = validFrom ?: old?.validFrom ?: now
                val to = if (validFrom == null && old != null) old.validTo else validTo
                val candidate = TariffCandidate(existingId ?: 0, params.name, params.vehicleTypeId, Validity(from, to), old?.active ?: true, params.quickMode)
                val others = dao.getAll().map { it.candidate() }
                TariffRules.overlapError(candidate, others)?.let { return@withTransaction AppError.Validation(it).err() }
                if (existingId == null) {
                    val id = dao.insert(
                        TariffEntity(
                            name = params.name.trim(), mode = params.mode, unitPriceMinor = params.unitPrice.minor,
                            unitMinutes = params.unitMinutes, fractionMinutes = params.fractionMinutes,
                            graceMinutes = params.graceMinutes, graceMode = params.graceMode,
                            maxAmountMinor = params.maxAmount?.minor, maxWindowMinutes = params.maxWindowMinutes,
                            roundingStep = params.roundingStep, rounding = params.rounding,
                            validFrom = from, validTo = to, active = true, version = 1,
                            createdAt = now, updatedAt = now,
                            vehicleTypeId = params.vehicleTypeId, initialAmountMinor = params.initialAmount.minor,
                            minAmountMinor = params.minAmount?.minor, quickMode = params.quickMode,
                            tiers = TariffTier.format(params.tiers).ifEmpty { null },
                        )
                    )
                    recordVersion(dao.getById(id)!!, now)
                    log(OperationType.TARIFF_CREATED, "id=$id;" + TariffSnapshotCodec.encode(params.copy(tariffId = id, version = 1)), now)
                    id.ok()
                } else {
                    old!!
                    val updated = old.copy(
                        name = params.name.trim(), mode = params.mode, unitPriceMinor = params.unitPrice.minor,
                        unitMinutes = params.unitMinutes, fractionMinutes = params.fractionMinutes,
                        graceMinutes = params.graceMinutes, graceMode = params.graceMode,
                        maxAmountMinor = params.maxAmount?.minor, maxWindowMinutes = params.maxWindowMinutes,
                        roundingStep = params.roundingStep, rounding = params.rounding,
                        version = old.version + 1, updatedAt = now,
                        validFrom = from, validTo = to,
                        vehicleTypeId = params.vehicleTypeId, initialAmountMinor = params.initialAmount.minor,
                        minAmountMinor = params.minAmount?.minor, quickMode = params.quickMode,
                            tiers = TariffTier.format(params.tiers).ifEmpty { null },
                    )
                    dao.update(updated)
                    recordVersion(updated, now)
                    log(
                        OperationType.TARIFF_UPDATED,
                        "antes={${TariffSnapshotCodec.encode(old.toParams())}};despues={${TariffSnapshotCodec.encode(updated.toParams())}}",
                        now,
                    )
                    existingId.ok()
                }
            }
        }
    }

    suspend fun setActive(id: Long, active: Boolean): AppResult<Unit> = storageCall("No se pudo cambiar el estado de la tarifa") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val t = dao.getById(id) ?: return@withTransaction AppError.NotFound("La tarifa no existe").err()
            if (active) {
                val others = dao.getAll().map { it.candidate() }
                TariffRules.overlapError(t.candidate().copy(active = true), others)
                    ?.let { return@withTransaction AppError.Validation(it).err() }
            }
            val now = time.nowMillis()
            dao.update(t.copy(active = active, updatedAt = now))
            log(OperationType.TARIFF_STATUS_CHANGED, "id=$id;activa=$active", now)
            Unit.ok()
        }
    }

    private fun TariffEntity.candidate() = TariffCandidate(id, name, vehicleTypeId, Validity(validFrom, validTo), active, quickMode)

    private suspend fun recordVersion(t: TariffEntity, now: Long) {
        dao.insertVersion(
            TariffVersionEntity(
                tariffId = t.id, version = t.version, snapshot = TariffSnapshotCodec.encode(t.toParams()),
                validFrom = t.validFrom, validTo = t.validTo, createdAt = now,
            )
        )
    }

    private suspend fun log(type: OperationType, details: String, at: Long) {
        db.operationLogDao().insert(OperationLogEntity(type = type, stayId = null, paymentId = null, at = at, details = details))
    }
}
