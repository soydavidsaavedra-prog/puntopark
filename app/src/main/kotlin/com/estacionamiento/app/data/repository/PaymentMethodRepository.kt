package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.PaymentMethodEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentMethodKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Métodos de pago definidos por el operador. No se borran: se desactivan. */
class PaymentMethodRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val dao = db.paymentMethodDao()

    val all: Flow<List<PaymentMethodEntity>> = dao.observeAll()
    val active: Flow<List<PaymentMethodEntity>> = dao.observeActive()

    /**
     * Métodos activos sin clasificar: lo que se cobra con ellos no entra al efectivo
     * esperado (no se adivina), así que el dueño debe indicar si son efectivo o electrónicos.
     */
    val unclassified: Flow<List<PaymentMethodEntity>> = active.map { list -> list.filter { it.kind == PaymentMethodKind.UNSPECIFIED } }

    /** [kind] decide la verificación inicial de sus pagos; sin clasificar si no se indica. */
    suspend fun add(rawName: String, kind: PaymentMethodKind = PaymentMethodKind.UNSPECIFIED): AppResult<Long> {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return it.err() }
        val name = rawName.trim()
        if (name.isEmpty()) return AppError.Validation("Escribe el nombre del método de pago").err()
        if (name.length > 24) return AppError.Validation("El nombre no puede superar 24 caracteres").err()
        return storageCall("No se pudo guardar el método de pago") {
            db.withTransaction<AppResult<Long>> {
                if (dao.getByName(name) != null) return@withTransaction AppError.Conflict("Ya existe un método llamado «$name»").err()
                val now = time.nowMillis()
                val id = dao.insert(PaymentMethodEntity(name = name, active = true, sortOrder = dao.maxSortOrder() + 1, createdAt = now, kind = kind))
                db.operationLogDao().insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = now, details = "metodo_pago_creado=$name;tipo=$kind"))
                id.ok()
            }
        }
    }

    /**
     * Clasifica un método como efectivo o electrónico. Los pagos ya registrados conservan
     * su verificación original; la cuadratura de la caja abierta usa la clase actual del
     * método, y los cierres ya guardados no cambian.
     */
    suspend fun setKind(id: Long, kind: PaymentMethodKind): AppResult<Unit> = storageCall("No se pudo actualizar el método de pago") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val m = dao.getById(id) ?: return@withTransaction AppError.NotFound("El método no existe").err()
            dao.update(m.copy(kind = kind))
            db.operationLogDao().insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = time.nowMillis(), details = "metodo_pago=${m.name};tipo_antes=${m.kind};tipo_despues=$kind"))
            Unit.ok()
        }
    }

    suspend fun setActive(id: Long, active: Boolean): AppResult<Unit> = storageCall("No se pudo actualizar el método de pago") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val m = dao.getById(id) ?: return@withTransaction AppError.NotFound("El método no existe").err()
            dao.update(m.copy(active = active))
            db.operationLogDao().insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = time.nowMillis(), details = "metodo_pago=${m.name};activo=$active"))
            Unit.ok()
        }
    }
}
