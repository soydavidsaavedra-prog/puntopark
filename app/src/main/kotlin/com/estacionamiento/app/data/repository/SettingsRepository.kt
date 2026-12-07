package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.ok
import com.estacionamiento.core.err
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.model.OperationType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Identidad fija de la app. El nombre y la moneda no se configuran en el teléfono:
 * el nombre sale de `cliente/cliente.json` ([Cliente]) y se opera solo en pesos
 * chilenos, sin decimales ("CLP 10.000").
 */
object Branding {
    const val NAME = Cliente.NOMBRE
    val CURRENCY: CurrencySpec = CurrencySpec.CLP
}

/**
 * Ajustes locales del teléfono. Las claves de nombre y moneda que guardaron versiones
 * anteriores se conservan en la base, pero ya no se usan (ver [Branding]).
 */
data class ParkingSettings(
    /** Si es false (por defecto), la salida exige cobrar el total. */
    val allowPendingBalance: Boolean = false,
    /** Dirección MAC de la impresora emparejada elegida por el operador. */
    val printerAddress: String? = null,
    /**
     * Una versión anterior guardó importes con otra moneda o con decimales. Leerlos como
     * CLP cambiaría su valor, así que la app no opera y lo explica.
     */
    val legacyCurrencyConflict: Boolean = false,
    /** Versión de la configuración inicial que se terminó en este teléfono (0 = nunca). */
    val setupVersion: Int = 0,
) {
    val parkingName: String get() = Branding.NAME
    val currency: CurrencySpec get() = Branding.CURRENCY

    /** La guía de configuración inicial de esta versión aún no se terminó. */
    val setupPending: Boolean get() = setupVersion < SETUP_VERSION

    companion object {
        const val KEY_PARKING_NAME = "parking_name"
        const val KEY_CURRENCY_CODE = "currency_code"
        const val KEY_CURRENCY_DECIMALS = "currency_decimals"
        const val KEY_SETUP_COMPLETED = "setup_completed"
        const val KEY_ALLOW_PENDING = "allow_pending_balance"
        const val KEY_PRINTER_ADDRESS = "printer_address"
        const val KEY_SETUP_VERSION = "setup_version"

        /** Sube cuando la guía cambie y deba mostrarse otra vez (plan B.3). */
        const val SETUP_VERSION = 1

        fun from(values: Map<String, String>): ParkingSettings {
            val code = values[KEY_CURRENCY_CODE]?.trim()?.uppercase()
            val decimals = values[KEY_CURRENCY_DECIMALS]?.toIntOrNull()
            val conflict = (code != null && code != Branding.CURRENCY.code) || (decimals != null && decimals != Branding.CURRENCY.decimals)
            return ParkingSettings(
                allowPendingBalance = values[KEY_ALLOW_PENDING] == "true",
                printerAddress = values[KEY_PRINTER_ADDRESS]?.takeIf { it.isNotBlank() },
                legacyCurrencyConflict = conflict,
                setupVersion = values[KEY_SETUP_VERSION]?.toIntOrNull() ?: 0,
            )
        }
    }
}

class SettingsRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
) {
    val settings: Flow<ParkingSettings> =
        db.settingDao().observeAll().map { list -> ParkingSettings.from(list.associate { it.key to it.value }) }

    suspend fun setAllowPendingBalance(allow: Boolean): AppResult<Unit> = storageCall("No se pudo guardar el ajuste") {
        db.permissionError(Permission.EDIT_CONFIG)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val now = time.nowMillis()
            db.settingDao().upsertAll(listOf(SettingEntity(ParkingSettings.KEY_ALLOW_PENDING, allow.toString(), now)))
            db.operationLogDao().insert(
                OperationLogEntity(
                    type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = now,
                    details = "permitir_saldo_pendiente=$allow",
                )
            )
            Unit.ok()
        }
    }

    suspend fun current(): ParkingSettings = ParkingSettings.from(db.settingDao().getAll().associate { it.key to it.value })

    suspend fun setPrinterAddress(address: String, name: String): AppResult<Unit> = storageCall("No se pudo guardar la impresora") {
        db.permissionError(Permission.CONFIGURE_PRINTER)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val now = time.nowMillis()
            db.settingDao().upsertAll(listOf(SettingEntity(ParkingSettings.KEY_PRINTER_ADDRESS, address, now)))
            db.operationLogDao().insert(
                OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = now, details = "impresora=$name/$address")
            )
            Unit.ok()
        }
    }

    /** Marca terminada la configuración inicial de esta versión; no vuelve a abrirse sola. */
    suspend fun markSetupDone(): AppResult<Unit> = storageCall("No se pudo guardar la configuración inicial") {
        db.permissionError(Permission.CONFIGURE_PRINTER)?.let { return@storageCall it.err() }
        db.withTransaction<AppResult<Unit>> {
            val now = time.nowMillis()
            db.settingDao().upsertAll(listOf(SettingEntity(ParkingSettings.KEY_SETUP_VERSION, ParkingSettings.SETUP_VERSION.toString(), now)))
            db.operationLogDao().insert(
                OperationLogEntity(
                    type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = now,
                    details = "configuracion_inicial=v${ParkingSettings.SETUP_VERSION}",
                )
            )
            Unit.ok()
        }
    }
}
