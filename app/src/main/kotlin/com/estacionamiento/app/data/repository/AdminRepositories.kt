package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AgreementEntity
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.CashMovementEntity
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.db.SpecialTicketEntity
import com.estacionamiento.app.data.db.VehicleTypeEntity
import com.estacionamiento.app.data.sync.Actor
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.core.Uuids
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftSummary
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.pricing.SpecialTicketRules
import com.estacionamiento.domain.pricing.SpecialTicketTerms
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.report.Csv
import com.estacionamiento.domain.report.PeriodReport
import com.estacionamiento.domain.report.ReportAggregator
import com.estacionamiento.domain.report.ReportPayment
import com.estacionamiento.domain.report.ReportStay
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.tariff.AgreementTerms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.time.ZoneId

internal suspend fun AppDatabase.audit(type: OperationType, at: Long, details: String, deviceId: String? = null, operationId: String? = null, shiftRef: String? = null) {
    operationLogDao().insert(
        OperationLogEntity(
            type = type, stayId = null, paymentId = null, at = at, details = details,
            deviceId = deviceId, operationId = operationId, shiftRef = shiftRef,
        )
    )
}

/** Categorías de vehículo. Solo nombres: los precios están en las tarifas. No se borran: se desactivan. */
class VehicleTypeRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val dao = db.vehicleTypeDao()

    val all: Flow<List<VehicleTypeEntity>> = dao.observeAll()
    val active: Flow<List<VehicleTypeEntity>> = dao.observeActive()

    suspend fun save(existingId: Long?, rawName: String): AppResult<Long> {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return it.err() }
        val name = rawName.trim()
        if (name.isEmpty()) return AppError.Validation("Escribe el nombre del tipo de vehículo").err()
        if (name.length > 24) return AppError.Validation("El nombre no puede superar 24 caracteres").err()
        return storageCall("No se pudo guardar el tipo de vehículo") {
            db.withTransaction<AppResult<Long>> {
                val clash = dao.getByName(name)
                if (clash != null && clash.id != existingId) return@withTransaction AppError.Conflict("Ya existe «$name»").err()
                val now = time.nowMillis()
                if (existingId == null) {
                    val id = dao.insert(VehicleTypeEntity(name = name, active = true, sortOrder = dao.maxSortOrder() + 1, createdAt = now, updatedAt = now))
                    db.audit(OperationType.VEHICLE_TYPE_CHANGED, now, "creado=$name;id=$id")
                    id.ok()
                } else {
                    val old = dao.getById(existingId) ?: return@withTransaction AppError.NotFound("El tipo no existe").err()
                    dao.update(old.copy(name = name, updatedAt = now))
                    db.audit(OperationType.VEHICLE_TYPE_CHANGED, now, "id=$existingId;antes=${old.name};despues=$name")
                    existingId.ok()
                }
            }
        }
    }

    suspend fun setActive(id: Long, active: Boolean): AppResult<Unit> = storageCall("No se pudo actualizar el tipo de vehículo") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val t = dao.getById(id) ?: return@withTransaction AppError.NotFound("El tipo no existe").err()
            val now = time.nowMillis()
            dao.update(t.copy(active = active, updatedAt = now))
            db.audit(OperationType.VEHICLE_TYPE_CHANGED, now, "id=$id;activo=$active")
            Unit.ok()
        }
    }
}

/** Datos editables de un convenio. */
data class AgreementDraft(
    val name: String,
    val entityName: String?,
    val code: String?,
    val kind: AgreementKind,
    val value: Long,
    val agreedTariffId: Long?,
    val vehicleTypeId: Long?,
    val validFrom: Long,
    val validTo: Long?,
)

/** Convenios con empresas o instituciones. No se borran: se desactivan. */
class AgreementRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val dao = db.agreementDao()

    val all: Flow<List<AgreementEntity>> = dao.observeAll()
    val active: Flow<List<AgreementEntity>> = dao.observeActive()

    suspend fun get(id: Long): AgreementEntity? = dao.getById(id)

    suspend fun save(existingId: Long?, d: AgreementDraft): AppResult<Long> {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return it.err() }
        val name = d.name.trim()
        val error = when {
            name.isEmpty() -> "El nombre del convenio es obligatorio"
            d.kind == AgreementKind.AGREED_TARIFF && d.agreedTariffId == null -> "Elige la tarifa acordada"
            else -> AgreementTerms(name, d.kind, d.value).validationError() ?: Validity(d.validFrom, d.validTo).error()
        }
        if (error != null) return AppError.Validation(error).err()
        return storageCall("No se pudo guardar el convenio") {
            db.withTransaction<AppResult<Long>> {
                val now = time.nowMillis()
                val clean = d.copy(name = name, entityName = d.entityName?.trim()?.ifEmpty { null }, code = d.code?.trim()?.uppercase()?.ifEmpty { null })
                val summary = "nombre=$name;tipo=${d.kind};valor=${d.value};tarifa=${d.agreedTariffId};vehiculo=${d.vehicleTypeId};desde=${d.validFrom};hasta=${d.validTo}"
                if (existingId == null) {
                    val id = dao.insert(
                        AgreementEntity(
                            name = clean.name, kind = clean.kind, value = clean.value, agreedTariffId = clean.agreedTariffId,
                            validFrom = clean.validFrom, validTo = clean.validTo, active = true, createdAt = now, updatedAt = now,
                            code = clean.code, entityName = clean.entityName, vehicleTypeId = clean.vehicleTypeId,
                        )
                    )
                    db.audit(OperationType.AGREEMENT_CHANGED, now, "creado=$id;$summary")
                    id.ok()
                } else {
                    val old = dao.getById(existingId) ?: return@withTransaction AppError.NotFound("El convenio no existe").err()
                    dao.update(
                        old.copy(
                            name = clean.name, kind = clean.kind, value = clean.value, agreedTariffId = clean.agreedTariffId,
                            validFrom = clean.validFrom, validTo = clean.validTo, updatedAt = now,
                            code = clean.code, entityName = clean.entityName, vehicleTypeId = clean.vehicleTypeId,
                        )
                    )
                    db.audit(OperationType.AGREEMENT_CHANGED, now, "editado=$existingId;$summary")
                    existingId.ok()
                }
            }
        }
    }

    suspend fun setActive(id: Long, active: Boolean): AppResult<Unit> = storageCall("No se pudo actualizar el convenio") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val a = dao.getById(id) ?: return@withTransaction AppError.NotFound("El convenio no existe").err()
            val now = time.nowMillis()
            dao.update(a.copy(active = active, updatedAt = now))
            db.audit(OperationType.AGREEMENT_CHANGED, now, "id=$id;activo=$active")
            Unit.ok()
        }
    }
}

/** Datos para emitir un ticket especial. [value] según [mode] (ver [SpecialTicketTerms]). */
data class SpecialTicketDraft(
    val name: String,
    val description: String?,
    val mode: SpecialTicketMode,
    val value: Long,
    val maxDurationMinutes: Int?,
    val overtimeTariffId: Long?,
    val maxUses: Int?,
    val validFrom: Long,
    val validTo: Long?,
)

/**
 * Tickets especiales: cada emisión tiene su propio código (QR `ESP1:`), vigencia
 * y usos. Se usan al cobrar una estancia; no se borran: se anulan con motivo.
 */
class SpecialTicketRepository(private val db: AppDatabase, private val time: TimeSource, private val outbox: SyncOutbox) {
    private val dao = db.specialTicketDao()

    val all: Flow<List<SpecialTicketEntity>> = dao.observeAll()

    suspend fun findByCode(raw: String): SpecialTicketEntity? = dao.getByCode(PublicCode.normalize(raw))

    suspend fun issue(d: SpecialTicketDraft): AppResult<SpecialTicketEntity> {
        db.permissionError(Permission.ISSUE_SPECIAL_TICKET)?.let { return it.err() }
        val terms = SpecialTicketTerms(d.name.trim(), d.mode, d.value, d.maxDurationMinutes)
        SpecialTicketRules.definitionError(terms, Validity(d.validFrom, d.validTo), d.maxUses)?.let { return AppError.Validation(it).err() }
        return storageCall("No se pudo emitir el ticket especial") {
            db.withTransaction<AppResult<SpecialTicketEntity>> {
                val now = time.nowMillis()
                val code = uniqueCode()
                val t = SpecialTicketEntity(
                    name = terms.name, description = d.description?.trim()?.ifEmpty { null }, mode = d.mode, priceMinor = d.value,
                    maxDurationMinutes = d.maxDurationMinutes, overtimeTariffId = d.overtimeTariffId, maxUses = d.maxUses, usesCount = 0,
                    validFrom = d.validFrom, validTo = d.validTo, validationCode = code, active = true, createdAt = now, updatedAt = now,
                )
                val saved = t.copy(id = dao.insert(t))
                val deviceId = outbox.deviceId()
                val shift = db.shiftDao().open()?.uuid
                val opId = outbox.enqueue(
                    SyncOperationType.SPECIAL_TICKET_ISSUED, SyncEntityType.SPECIAL_TICKET, saved.uuid, null,
                    OperationPayloads.specialTicketIssued(
                        saved.uuid, code, saved.name, saved.mode.name, saved.priceMinor, saved.maxDurationMinutes,
                        saved.maxUses, saved.validFrom, saved.validTo, now,
                    ),
                    now, deviceId, Actor(db.operatorRef(), shift),
                )
                db.audit(OperationType.SPECIAL_TICKET_ISSUED, now, "codigo=$code;nombre=${saved.name};modo=${saved.mode};valor=${saved.priceMinor}", deviceId, opId, shift)
                saved.ok()
            }
        }
    }

    suspend fun void(id: Long, reason: String): AppResult<Unit> {
        db.permissionError(Permission.VOID_SPECIAL_TICKET)?.let { return it.err() }
        val why = reason.trim()
        if (why.length < 5) return AppError.Validation("Indica el motivo (al menos 5 caracteres)").err()
        return storageCall("No se pudo anular el ticket especial") {
            db.withTransaction<AppResult<Unit>> {
                val t = dao.getById(id) ?: return@withTransaction AppError.NotFound("El ticket no existe").err()
                if (t.status == SpecialTicketIssueStatus.VOIDED) return@withTransaction AppError.Conflict("El ticket ya estaba anulado").err()
                val now = time.nowMillis()
                dao.update(t.copy(status = SpecialTicketIssueStatus.VOIDED, voidReason = why, active = false, updatedAt = now))
                val deviceId = outbox.deviceId()
                val shift = db.shiftDao().open()?.uuid
                val opId = outbox.enqueue(
                    SyncOperationType.SPECIAL_TICKET_VOIDED, SyncEntityType.SPECIAL_TICKET, t.uuid, null,
                    OperationPayloads.specialTicketVoided(t.uuid, now, why), now, deviceId, Actor(db.operatorRef(), shift),
                    // Solo el dueño llega aquí (VOID_SPECIAL_TICKET): es quien autoriza, el servidor lo acepta.
                    authorization = AuthorizationStatus.NOT_REQUIRED,
                )
                db.audit(OperationType.SPECIAL_TICKET_VOIDED, now, "codigo=${t.validationCode};motivo=$why", deviceId, opId, shift)
                Unit.ok()
            }
        }
    }

    private suspend fun uniqueCode(): String {
        repeat(20) {
            val code = PublicCode.generate()
            // Distinto de cualquier ticket especial y de cualquier estancia: un código no puede significar dos cosas.
            if (dao.getByCode(code) == null && db.stayDao().getByPublicCode(code) == null) return code
        }
        throw IllegalStateException("No se pudo generar un código único")
    }
}

/** Reportes y exportación CSV a partir de Room. Solo lee. */
class ReportRepository(private val db: AppDatabase, private val time: TimeSource) {
    private suspend fun data(from: Long, to: Long): Pair<List<ReportStay>, List<ReportPayment>> {
        val stays = db.stayDao().between(from, to).map {
            ReportStay(
                it.publicCode, it.plate, it.vehicleTypeName, it.entryAt, it.exitAt, it.status,
                it.totalMinor?.let(::Money), Money(it.paidMinor), it.balanceMinor?.let(::Money), it.pricingSource,
            )
        }
        val payments = db.paymentDao().between(from, to).map { ReportPayment(it.paidAt, Money(it.amountMinor), it.methodName, it.status == PaymentStatus.VOIDED) }
        return stays to payments
    }

    /** Resumen administrativo de un período (mezcla turnos a propósito): solo supervisora y dueño. */
    suspend fun report(from: Long, to: Long): AppResult<PeriodReport> = storageCall("No se pudo calcular el reporte") {
        db.permissionError(Permission.VIEW_REPORTS)?.let { return@storageCall it.err() }
        val (stays, payments) = data(from, to)
        ReportAggregator.aggregate(from, to, stays, payments).ok()
    }

    /** CSV de estancias y de pagos del período. Registra la exportación en la auditoría. */
    suspend fun exportCsv(from: Long, to: Long, zone: ZoneId): AppResult<Pair<String, String>> = storageCall("No se pudo preparar la exportación") {
        db.permissionError(Permission.VIEW_REPORTS)?.let { return@storageCall it.err() }
        val (stays, payments) = data(from, to)
        db.audit(OperationType.REPORT_EXPORTED, time.nowMillis(), "desde=$from;hasta=$to;estancias=${stays.size};pagos=${payments.size}")
        (Csv.stays(stays, zone) to Csv.payments(payments, zone)).ok()
    }

    suspend fun latestAudit(limit: Int = 200): AppResult<List<OperationLogEntity>> = storageCall("No se pudo leer la auditoría") {
        db.permissionError(Permission.VIEW_REPORTS)?.let { return@storageCall it.err() }
        db.operationLogDao().latest(limit).ok()
    }
}

/**
 * Copia de seguridad local: copia el archivo de Room a donde el operador elija
 * (Android lo pide con el selector del sistema). No se envía a ningún servidor.
 */
class BackupRepository(private val db: AppDatabase, private val dbFile: File, private val time: TimeSource) {
    /** Escribe la copia en [out] y devuelve los bytes copiados. Restaurar no está implementado. */
    suspend fun writeTo(out: OutputStream): AppResult<Long> = storageCall("No se pudo crear la copia de seguridad") {
        db.permissionError(Permission.CREATE_BACKUP)?.let { return@storageCall it.err() }
        val bytes = withContext(Dispatchers.IO) {
            // Lleva al archivo principal lo que aún está en el registro WAL.
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
            // Dentro de una transacción nadie escribe mientras se copia.
            db.withTransaction { dbFile.inputStream().use { it.copyTo(out) } }.also { out.flush() }
        }
        db.audit(OperationType.BACKUP_CREATED, time.nowMillis(), "bytes=$bytes;version=${db.openHelper.readableDatabase.version}")
        bytes.ok()
    }
}
