package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.OpenShiftRef
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.quickaccess.CriticalActions
import com.estacionamiento.domain.quickaccess.UnlockMethod
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** UUID del trabajador con sesión verificada en este teléfono, o null. Lo usan todos los registros. */
suspend fun AppDatabase.operatorRef(): String? =
    settingDao().getValue(Migrations.OPERATOR_USER_KEY)?.takeIf { it.isNotBlank() }

/** Quién opera el teléfono ahora, según la última verificación guardada. */
suspend fun AppDatabase.currentOperator(): Operator =
    OperatorRepository.toOperator(settingDao().getAll().associate { it.key to it.value })

/** Cómo entró quien opera ahora. Sin dato (versiones anteriores) = correo y contraseña. */
suspend fun AppDatabase.unlockMethod(): UnlockMethod =
    UnlockMethod.entries.firstOrNull { it.name == settingDao().getValue(OperatorRepository.KEY_UNLOCK_METHOD) } ?: UnlockMethod.PASSWORD

/**
 * Error si quien opera no tiene [permission]. Las pantallas ya ocultan lo no permitido;
 * esto evita que una acción se haga igual por otro camino. Las acciones críticas además
 * exigen haber entrado con contraseña, no solo con el PIN (ver [CriticalActions]).
 */
suspend fun AppDatabase.permissionError(permission: Permission): AppError? =
    (AccessPolicy.denial(currentOperator(), permission) ?: CriticalActions.denial(unlockMethod(), permission))
        ?.let { AppError.Validation(it) }

/** El turno abierto en este teléfono, para las reglas de operación. */
suspend fun AppDatabase.openShiftRef(): OpenShiftRef? =
    shiftDao().open()?.let { OpenShiftRef(it.uuid, it.userRef, it.openedByName) }

/**
 * Error si [permission] no se puede hacer ahora: exige sesión verificada, rol y la caja
 * abierta (ver [OperatingRules]). Es la compuerta de toda operación financiera.
 */
suspend fun AppDatabase.operatingError(permission: Permission): AppError? =
    OperatingRules.denial(currentOperator(), permission, openShiftRef())?.let { AppError.Validation(it) }

/**
 * Quién opera el teléfono. Se guarda en `app_setting` para seguir funcionando sin
 * conexión con la última verificación: el rol siempre lo confirma el servidor
 * (`public.profile`) al iniciar sesión, nunca se elige en el teléfono.
 *
 * Sin una cuenta verificada no se opera (ver AccessPolicy y OperatingRules).
 */
class OperatorRepository(private val db: AppDatabase, private val time: TimeSource) {
    private val settings = db.settingDao()

    val operator: Flow<Operator> = settings.observeAll()
        .map { list -> toOperator(list.associate { it.key to it.value }) }
        .distinctUntilChanged()

    suspend fun current(): Operator = db.currentOperator()

    suspend fun permissionError(permission: Permission): AppError? = db.permissionError(permission)

    suspend fun unlockMethod(): UnlockMethod = db.unlockMethod()

    /**
     * La cuenta quedó identificada: con correo y contraseña (el servidor confirmó el perfil)
     * o con su PIN en este teléfono (última verificación del servidor guardada).
     */
    suspend fun setVerified(userId: String, displayName: String, role: StaffRole, method: UnlockMethod = UnlockMethod.PASSWORD) = db.withTransaction {
        val previous = settings.getValue(Migrations.OPERATOR_USER_KEY)
        val now = time.nowMillis()
        settings.upsertAll(
            listOf(
                SettingEntity(Migrations.OPERATOR_USER_KEY, userId, now),
                SettingEntity(KEY_NAME, displayName, now),
                SettingEntity(KEY_ROLE, role.name, now),
                SettingEntity(KEY_VERIFIED_AT, now.toString(), now),
                SettingEntity(KEY_LINKED, "true", now),
                SettingEntity(KEY_UNLOCK_METHOD, method.name, now),
            )
        )
        if (previous != userId) {
            db.operationLogDao().insert(
                OperationLogEntity(
                    type = OperationType.OPERATOR_CHANGED, stayId = null, paymentId = null, at = now,
                    details = "inicio_sesion;usuario=$userId;rol=${role.name};metodo=${method.name}", actorUserRef = userId,
                )
            )
        }
    }

    /** Cierre de sesión, cuenta desactivada o sin perfil: nadie queda como autor. */
    suspend fun clear(reason: String) = db.withTransaction {
        val previous = settings.getValue(Migrations.OPERATOR_USER_KEY)?.takeIf { it.isNotBlank() } ?: return@withTransaction
        val now = time.nowMillis()
        settings.upsertAll(
            listOf(
                SettingEntity(Migrations.OPERATOR_USER_KEY, "", now),
                SettingEntity(KEY_NAME, "", now),
                SettingEntity(KEY_ROLE, "", now),
                SettingEntity(KEY_UNLOCK_METHOD, "", now),
            )
        )
        db.operationLogDao().insert(
            OperationLogEntity(
                type = OperationType.OPERATOR_CHANGED, stayId = null, paymentId = null, at = now,
                details = "fin_sesion;usuario=$previous;motivo=$reason", actorUserRef = previous,
            )
        )
    }

    companion object {
        const val KEY_NAME = "operator_name"
        const val KEY_ROLE = "operator_role"
        const val KEY_VERIFIED_AT = "operator_verified_at"
        const val KEY_LINKED = "operator_device_linked"
        const val KEY_UNLOCK_METHOD = "operator_unlock_method"

        fun toOperator(v: Map<String, String>): Operator {
            val id = v[Migrations.OPERATOR_USER_KEY]?.takeIf { it.isNotBlank() }
            val role = StaffRole.entries.firstOrNull { it.name == v[KEY_ROLE] }
            return when {
                id != null && role != null -> Operator.Member(id, v[KEY_NAME].orEmpty(), role)
                v[KEY_LINKED] == "true" -> Operator.Anonymous
                else -> Operator.Unlinked
            }
        }
    }
}
