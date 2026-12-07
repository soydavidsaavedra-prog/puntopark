package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.ExistingTariff
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Resultado de cargar las tarifas y métodos confirmados. */
data class SeedResult(
    /** false = ya se habían cargado en este teléfono: no se cambió nada. */
    val ran: Boolean,
    val createdTariffs: List<String>,
    val createdMethods: List<String>,
    val skipped: List<String>,
)

/**
 * Carga, a pedido del administrador, las tarifas y métodos de pago confirmados
 * ([ConfirmedDefaults]). Es idempotente: la primera vez crea solo lo que falta y
 * deja la marca `seed_tarifas_v1`; las siguientes no hacen nada. Nunca modifica
 * tarifas ni métodos existentes, así que las ediciones del administrador se respetan.
 * Todo se guarda junto o nada.
 */
class DefaultsRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val tariffs: TariffRepository,
    private val methods: PaymentMethodRepository,
) {
    val loaded: Flow<Boolean> = db.settingDao().observeAll().map { list -> list.any { it.key == ConfirmedDefaults.SEED_MARK_KEY } }

    suspend fun loadConfirmed(): AppResult<SeedResult> {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return it.err() }
        return storageCall("No se pudieron cargar las tarifas") {
            try {
                db.withTransaction<AppResult<SeedResult>> {
                    if (db.settingDao().getValue(ConfirmedDefaults.SEED_MARK_KEY) != null) {
                        return@withTransaction SeedResult(false, emptyList(), emptyList(), emptyList()).ok()
                    }
                    val truckType = db.vehicleTypeDao().getByName("Camión")?.takeIf { it.active }
                    val plan = ConfirmedDefaults.plan(
                        db.tariffDao().getAll().map { ExistingTariff(it.name, it.quickMode, it.vehicleTypeId, it.active) },
                        db.paymentMethodDao().getAll().map { it.name },
                        truckType?.id,
                    )
                    // Cada alta pasa por las mismas validaciones que una hecha a mano.
                    for (t in plan.tariffs) {
                        val r = tariffs.save(null, t.copy(vehicleTypeName = if (t.vehicleTypeId != null) truckType?.name else null))
                        if (r is AppResult.Err) throw SeedFailed("${t.name}: ${r.error.message}")
                    }
                    for ((name, kind) in plan.methods) {
                        val r = methods.add(name, kind)
                        if (r is AppResult.Err) throw SeedFailed("$name: ${r.error.message}")
                    }
                    val now = time.nowMillis()
                    db.settingDao().upsertAll(listOf(SettingEntity(ConfirmedDefaults.SEED_MARK_KEY, now.toString(), now)))
                    db.operationLogDao().insert(
                        OperationLogEntity(
                            type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = now,
                            details = "carga_inicial=${ConfirmedDefaults.SEED_MARK_KEY};tarifas=${plan.tariffs.joinToString(",") { it.name }}" +
                                ";metodos=${plan.methods.joinToString(",") { it.first }};omitidas=${plan.skipped.size}",
                        )
                    )
                    SeedResult(true, plan.tariffs.map { it.name }, plan.methods.map { it.first }, plan.skipped).ok()
                }
            } catch (e: SeedFailed) {
                // La excepción revierte la transacción: no queda nada a medias.
                AppError.Validation("No se cargó nada. ${e.message}").err()
            }
        }
    }

    private class SeedFailed(message: String) : RuntimeException(message)
}
