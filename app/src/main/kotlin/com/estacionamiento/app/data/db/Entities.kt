package com.estacionamiento.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PaymentVerification
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode

/*
 * Convenciones del esquema:
 * - Instantes en milisegundos Unix UTC (sufijo `At`); se muestran en hora local.
 * - Importes en unidades menores enteras (sufijo `Minor`), nunca coma flotante.
 * - Enumeraciones guardadas por nombre (conversor integrado de Room).
 * - Las claves foráneas usan RESTRICT: no se puede borrar una tarifa, convenio o
 *   estancia con historial. Las correcciones se registran, no se sobrescriben.
 * - Sincronización (esquema v2): estancias y pagos tienen `uuid` (identidad
 *   global, inmutable) y `deviceId`. El `id` Long sigue siendo la clave local.
 *   Usuario y turno (`*UserRef`, `*ShiftRef`) son null mientras no existan
 *   cuentas ni turnos reales: null significa «pendiente», nunca un usuario inventado.
 *   El estado de sincronización vive en `sync_operation`, separado del estado
 *   operativo de la estancia.
 */

/** Configuración clave/valor del establecimiento (nombre, moneda, etc.). */
@Entity(tableName = "app_setting")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
    val updatedAt: Long,
)

@Entity(tableName = "tariff", indices = [Index("active"), Index("vehicleTypeId"), Index(value = ["remoteUuid"], unique = true)])
data class TariffEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val mode: TariffMode,
    val unitPriceMinor: Long,
    val unitMinutes: Int,
    val fractionMinutes: Int,
    val graceMinutes: Int,
    val graceMode: GraceMode,
    val maxAmountMinor: Long?,
    val maxWindowMinutes: Int?,
    val roundingStep: Long,
    val rounding: AmountRounding,
    val validFrom: Long,
    val validTo: Long?,
    val active: Boolean,
    /** Se incrementa en cada edición; las estancias guardan la versión usada. */
    val version: Int,
    val createdAt: Long,
    val updatedAt: Long,
    /** v3: tipo de vehículo al que se limita; null = cualquier vehículo (se elige a mano). */
    val vehicleTypeId: Long? = null,
    /** v3: cargo inicial (unidades menores); 0 = sin cargo inicial. */
    @ColumnInfo(defaultValue = "0") val initialAmountMinor: Long = 0,
    /** v3: importe mínimo tras la cortesía; null = sin mínimo. */
    val minAmountMinor: Long? = null,
    /** v4: id de la tarifa en el servidor si vino de allí; null = creada en el teléfono. */
    val remoteUuid: String? = null,
    /** v4: versión del servidor aplicada por última vez (no la versión local). */
    val remoteVersion: Int? = null,
    /**
     * v6: modalidad rápida (General, Camión, Ticket diario); null = se elige a mano.
     * Solo existe en el teléfono: la configuración del servidor no la trae ni la cambia.
     */
    val quickMode: TariffQuickMode? = null,
    /**
     * v10: tramos iniciales («20=500, 40=800, 60=1500»: hasta minutos = precio total);
     * null = tarifa sin tramos. Ver [com.estacionamiento.domain.tariff.TariffTier].
     */
    val tiers: String? = null,
)

@Entity(tableName = "payment_method", indices = [Index(value = ["name"], unique = true), Index(value = ["remoteUuid"], unique = true)])
data class PaymentMethodEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val active: Boolean,
    val sortOrder: Int,
    val createdAt: Long,
    /** Efectivo o electrónico; decide la verificación inicial de sus pagos. */
    @ColumnInfo(defaultValue = "UNSPECIFIED") val kind: PaymentMethodKind = PaymentMethodKind.UNSPECIFIED,
    /** v4: id del método en el servidor si vino de allí; null = creado en el teléfono. */
    val remoteUuid: String? = null,
)

@Entity(
    tableName = "agreement",
    foreignKeys = [
        ForeignKey(entity = TariffEntity::class, parentColumns = ["id"], childColumns = ["agreedTariffId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index("agreedTariffId"), Index("active")],
)
data class AgreementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val kind: AgreementKind,
    /** Según [kind]: puntos básicos, importe en unidades menores o minutos. */
    val value: Long,
    val agreedTariffId: Long?,
    val validFrom: Long,
    val validTo: Long?,
    val active: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    /** v3: código corto opcional para buscarlo al cobrar. */
    val code: String? = null,
    /** v3: empresa o institución con la que se pactó. */
    val entityName: String? = null,
    /** v3: tipo de vehículo al que aplica; null = cualquiera. */
    val vehicleTypeId: Long? = null,
)

@Entity(
    tableName = "special_ticket",
    foreignKeys = [
        ForeignKey(entity = TariffEntity::class, parentColumns = ["id"], childColumns = ["overtimeTariffId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index(value = ["validationCode"], unique = true), Index("overtimeTariffId"), Index("active"), Index(value = ["uuid"], unique = true)],
)
data class SpecialTicketEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String?,
    val mode: SpecialTicketMode,
    val priceMinor: Long,
    val maxDurationMinutes: Int?,
    /** Tarifa para el tiempo que exceda [maxDurationMinutes], si se configura. */
    val overtimeTariffId: Long?,
    val maxUses: Int?,
    val usesCount: Int,
    val validFrom: Long,
    val validTo: Long?,
    val validationCode: String,
    val active: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    /** v3: identidad global del ticket emitido. */
    @ColumnInfo(defaultValue = "") val uuid: String = Uuids.random(),
    /** v3: estado del ticket emitido (vigente, agotado, vencido o anulado). */
    @ColumnInfo(defaultValue = "ACTIVE") val status: SpecialTicketIssueStatus = SpecialTicketIssueStatus.ACTIVE,
    val voidReason: String? = null,
)

@Entity(
    tableName = "stay",
    foreignKeys = [
        ForeignKey(entity = TariffEntity::class, parentColumns = ["id"], childColumns = ["tariffId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = AgreementEntity::class, parentColumns = ["id"], childColumns = ["agreementId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = SpecialTicketEntity::class, parentColumns = ["id"], childColumns = ["specialTicketId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [
        Index(value = ["publicCode"], unique = true),
        Index(value = ["uuid"], unique = true),
        Index(value = ["plate", "status"]),
        Index("status"),
        Index("entryAt"),
        Index("exitAt"),
        Index("tariffId"),
        Index("agreementId"),
        Index("specialTicketId"),
    ],
)
data class StayEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Código impreso en el ticket y en el QR. Único e irrepetible. */
    val publicCode: String,
    /** Matrícula normalizada (búsqueda y detección de duplicados). */
    val plate: String,
    /** Texto original capturado o tecleado, para auditoría. */
    val plateRaw: String,
    val entryAt: Long,
    val exitAt: Long?,
    val type: StayType,
    val status: StayStatus,
    val tariffId: Long,
    val tariffVersion: Int,
    /** Instantánea de [com.estacionamiento.domain.tariff.TariffParams] al registrar la entrada. */
    val tariffSnapshot: String,
    val agreementId: Long?,
    val agreementSnapshot: String?,
    val specialTicketId: Long?,
    /** Total calculado al cerrar; null mientras está activa. */
    val totalMinor: Long?,
    val paidMinor: Long,
    val balanceMinor: Long?,
    /** Desglose textual del cálculo aplicado al cerrar. */
    val chargeBreakdown: String?,
    val notes: String?,
    val printStatus: PrintStatus,
    val createdAt: Long,
    val updatedAt: Long,
    /** Identidad global e inmutable de la estancia (también su id de petición de ingreso). */
    @ColumnInfo(defaultValue = "") val uuid: String = Uuids.random(),
    /** Dispositivo donde se registró el ingreso. */
    @ColumnInfo(defaultValue = "") val deviceId: String = "",
    /** Usuario y turno del ingreso y de la salida: null = pendiente (aún no hay cuentas ni turnos). */
    val entryUserRef: String? = null,
    val entryShiftRef: String? = null,
    val exitUserRef: String? = null,
    val exitShiftRef: String? = null,
    /** v3: tipo de vehículo elegido al entrar (id y nombre en ese momento). */
    val vehicleTypeId: Long? = null,
    val vehicleTypeName: String? = null,
    /** v3: de dónde salió el precio al cerrar (tarifa, convenio o ticket especial). */
    val pricingSource: PricingSource? = null,
)

@Entity(
    tableName = "payment",
    foreignKeys = [
        ForeignKey(entity = StayEntity::class, parentColumns = ["id"], childColumns = ["stayId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = PaymentMethodEntity::class, parentColumns = ["id"], childColumns = ["methodId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [
        Index("stayId"),
        Index("methodId"),
        Index("paidAt"),
        // Evita registrar dos veces el mismo pago por reintentos de la interfaz.
        Index(value = ["idempotencyKey"], unique = true),
        Index(value = ["uuid"], unique = true),
    ],
)
data class PaymentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val stayId: Long,
    val amountMinor: Long,
    val methodId: Long,
    /** Nombre del método en el momento del pago (por si luego se renombra). */
    val methodName: String,
    val paidAt: Long,
    val reference: String?,
    /** Vigencia del registro (vigente o anulado). No indica verificación del dinero. */
    val status: PaymentStatus,
    val idempotencyKey: String,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "") val uuid: String = Uuids.random(),
    @ColumnInfo(defaultValue = "") val deviceId: String = "",
    /** Usuario y turno que cobró: null = pendiente (aún no hay cuentas ni turnos). */
    val userRef: String? = null,
    val shiftRef: String? = null,
    /** Qué se sabe del dinero: efectivo recibido, electrónico declarado, verificado... */
    @ColumnInfo(defaultValue = "UNCLASSIFIED") val verification: PaymentVerification = PaymentVerification.UNCLASSIFIED,
    /** v3: anulación del pago (el registro no se borra). */
    val voidedAt: Long? = null,
    val voidReason: String? = null,
)

@Entity(
    tableName = "operation_log",
    foreignKeys = [
        ForeignKey(entity = StayEntity::class, parentColumns = ["id"], childColumns = ["stayId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = PaymentEntity::class, parentColumns = ["id"], childColumns = ["paymentId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index("stayId"), Index("paymentId"), Index("at"), Index("type"), Index("operationId")],
)
data class OperationLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: OperationType,
    val stayId: Long?,
    val paymentId: Long?,
    val at: Long,
    /** Datos mínimos para auditar (valores anteriores/nuevos, motivo). */
    val details: String,
    /** Quién y desde dónde: null = pendiente hasta que existan cuentas y turnos. */
    val actorUserRef: String? = null,
    val shiftRef: String? = null,
    val deviceId: String? = null,
    /** Operación de la cola de sincronización que originó este registro, si la hay. */
    val operationId: String? = null,
)

/**
 * Cola persistente de operaciones pendientes de envío (outbox). Cada fila se
 * escribe en la misma transacción que el cambio que describe, así que no
 * puede existir un cambio sin su operación ni al revés. Las filas no se
 * borran: quedan como registro de lo enviado.
 *
 * - [operationId]: UUID inmutable; se reutiliza en todos los reintentos y es la
 *   clave de idempotencia ante el servidor.
 * - [seq]: orden de creación en este dispositivo (monótono).
 * - Estado y transiciones: [com.estacionamiento.domain.sync.SyncTransitions].
 */
@Entity(
    tableName = "sync_operation",
    indices = [
        Index(value = ["operationId"], unique = true),
        Index(value = ["state", "seq"]),
        Index("stayUuid"),
        Index("entityUuid"),
    ],
)
data class SyncOperationEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val operationId: String,
    val type: SyncOperationType,
    val entityType: SyncEntityType,
    val entityUuid: String,
    /** Estancia a la que pertenece (entrada, cobro, salida y correcciones comparten este valor). */
    val stayUuid: String?,
    /** Operación que la precede lógicamente (p. ej. el ingreso de la estancia que se cobra). */
    val causationOperationId: String?,
    val deviceId: String,
    /** null = pendiente hasta que existan cuentas y turnos. */
    val actorUserRef: String?,
    val shiftRef: String?,
    val authorization: AuthorizationStatus,
    val schemaVersion: Int,
    val payload: String,
    /** Instante en que ocurrió, con el reloj del teléfono. */
    val createdAt: Long,
    val state: SyncState,
    val attempts: Int,
    val lastAttemptAt: Long?,
    val lastError: String?,
    val acknowledgedAt: Long?,
    val serverNote: String?,
)

@Entity(
    tableName = "print_job",
    foreignKeys = [
        ForeignKey(entity = StayEntity::class, parentColumns = ["id"], childColumns = ["stayId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index("stayId"), Index("status")],
)
data class PrintJobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val stayId: Long?,
    val documentType: PrintDocumentType,
    /** 1 = original; >1 = reimpresión (el ticket conserva el mismo código). */
    @ColumnInfo(defaultValue = "1") val copyNumber: Int,
    val status: PrintStatus,
    val attempts: Int,
    val lastAttemptAt: Long?,
    val lastError: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** v3: categorías de vehículo. Solo nombres editables: no llevan precios. */
@Entity(tableName = "vehicle_type", indices = [Index(value = ["name"], unique = true)])
data class VehicleTypeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val active: Boolean,
    val sortOrder: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

/** v3: historial inmutable de versiones de cada tarifa (instantánea completa por versión). */
@Entity(
    tableName = "tariff_version",
    foreignKeys = [
        ForeignKey(entity = TariffEntity::class, parentColumns = ["id"], childColumns = ["tariffId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index(value = ["tariffId", "version"], unique = true)],
)
data class TariffVersionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tariffId: Long,
    val version: Int,
    /** [com.estacionamiento.domain.tariff.TariffSnapshotCodec]. */
    val snapshot: String,
    val validFrom: Long,
    val validTo: Long?,
    val createdAt: Long,
)

/** v3: cada uso de un ticket especial. Un ticket se usa una sola vez por estancia. */
@Entity(
    tableName = "special_ticket_use",
    foreignKeys = [
        ForeignKey(entity = SpecialTicketEntity::class, parentColumns = ["id"], childColumns = ["ticketId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = StayEntity::class, parentColumns = ["id"], childColumns = ["stayId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index(value = ["ticketId", "stayId"], unique = true), Index("stayId"), Index(value = ["uuid"], unique = true)],
)
data class SpecialTicketUseEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ticketId: Long,
    val stayId: Long,
    val usedAt: Long,
    /** v4: identidad global del uso (entityUuid de SPECIAL_TICKET_USED). */
    @ColumnInfo(defaultValue = "") val uuid: String = Uuids.random(),
)

/** v3: turno de caja de este teléfono. Cerrado no se modifica. */
@Entity(tableName = "shift", indices = [Index(value = ["uuid"], unique = true), Index("status")])
data class ShiftEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val deviceId: String,
    val status: ShiftStatus,
    val openedAt: Long,
    val openingFloatMinor: Long,
    val closedAt: Long?,
    val expectedCashMinor: Long?,
    val declaredCashMinor: Long?,
    val differenceMinor: Long?,
    val closeNote: String?,
    /** Quien abrió el turno (UUID de Supabase Auth). */
    val userRef: String?,
    /** v5: nombres y autor del cierre, guardados al momento para el reporte. */
    val openedByName: String? = null,
    val closedByRef: String? = null,
    val closedByName: String? = null,
    /** v5: reporte de cierre congelado (ShiftReportCodec). Un cierre histórico conserva sus importes. */
    val closeReport: String? = null,
)

/** v3: ingreso, retiro o ajuste manual de efectivo dentro de un turno. */
@Entity(
    tableName = "cash_movement",
    foreignKeys = [
        ForeignKey(entity = ShiftEntity::class, parentColumns = ["id"], childColumns = ["shiftId"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index(value = ["uuid"], unique = true), Index("shiftId")],
)
data class CashMovementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val shiftId: Long,
    val type: CashMovementType,
    /** Positivo en ingresos y retiros; con signo en ajustes. */
    val amountMinor: Long,
    val reason: String,
    val at: Long,
    /**
     * v7: si lo registró supervisora o dueño (el servidor lo acepta sin revisión, pero la
     * salida igual se confirma en el panel). null en movimientos anteriores.
     */
    val registeredByStaff: Boolean? = null,
    /** v7: última revisión informada por el servidor (APPROVED o REJECTED) y su motivo. */
    val reviewDecision: String? = null,
    val reviewNote: String? = null,
    /** v7: el servidor informó la ejecución confirmada del retiro o gasto aprobado. */
    val executed: Boolean? = null,
)

/**
 * v8: solicitud de autorización de una acción sensible (anular una estancia, corregir una
 * matrícula, anular un pago). Pedirla no cambia nada: la acción se aplica una sola vez, recién
 * cuando el servidor informa que esta misma solicitud quedó AUTHORIZED.
 */
@Entity(
    tableName = "authorization_request",
    indices = [Index(value = ["uuid"], unique = true), Index("stayId")],
)
data class AuthorizationRequestEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Identificador de la solicitud en el servidor (`p_id`, idempotente). */
    val uuid: String = Uuids.random(),
    val kind: com.estacionamiento.domain.sync.AuthorizationKind,
    val stayId: Long,
    val stayUuid: String,
    val paymentId: Long? = null,
    val paymentUuid: String? = null,
    val reason: String,
    /** Datos de la acción pedida en JSON (p. ej. la matrícula corregida). */
    val payload: String = "{}",
    /** Quién la pidió: viaja con su sesión y solo esa persona la puede usar. */
    val requesterRef: String,
    val deviceId: String,
    val requestedAt: Long,
    val state: com.estacionamiento.domain.sync.AuthorizationState,
    val decisionNote: String? = null,
    val lastError: String? = null,
    /** Operación de la cola que la aplicó. */
    val appliedOperationId: String? = null,
    val updatedAt: Long,
    /**
     * v9: vencimiento en el reloj de este teléfono, traducido del que informó el servidor con
     * la diferencia entre ambos relojes medida al recibirlo. null = el servidor aún no lo dijo.
     */
    val expiresAt: Long? = null,
)
