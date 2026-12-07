package com.estacionamiento.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Base de datos local (SQLite). Toda la operación funciona sin conexión.
 *
 * Cambios de esquema: subir [version], añadir una migración explícita en
 * [Migrations] y versionar el JSON exportado en `app/schemas`. Nunca se usa
 * `fallbackToDestructiveMigration`: perdería estancias y pagos.
 */
@Database(
    entities = [
        SettingEntity::class,
        TariffEntity::class,
        PaymentMethodEntity::class,
        AgreementEntity::class,
        SpecialTicketEntity::class,
        StayEntity::class,
        PaymentEntity::class,
        OperationLogEntity::class,
        PrintJobEntity::class,
        SyncOperationEntity::class,
        VehicleTypeEntity::class,
        TariffVersionEntity::class,
        SpecialTicketUseEntity::class,
        ShiftEntity::class,
        CashMovementEntity::class,
        AuthorizationRequestEntity::class,
    ],
    version = AppDatabase.VERSION,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun settingDao(): SettingDao
    abstract fun tariffDao(): TariffDao
    abstract fun paymentMethodDao(): PaymentMethodDao
    abstract fun stayDao(): StayDao
    abstract fun paymentDao(): PaymentDao
    abstract fun operationLogDao(): OperationLogDao
    abstract fun printJobDao(): PrintJobDao
    abstract fun syncOperationDao(): SyncOperationDao
    abstract fun vehicleTypeDao(): VehicleTypeDao
    abstract fun agreementDao(): AgreementDao
    abstract fun specialTicketDao(): SpecialTicketDao
    abstract fun shiftDao(): ShiftDao
    abstract fun authorizationRequestDao(): AuthorizationRequestDao

    companion object {
        const val NAME = "estacionamiento.db"

        /** Versión del esquema; la restauración de copias la usa para aceptar o migrar. */
        const val VERSION = 10

        fun build(context: Context, name: String? = NAME): AppDatabase {
            val builder = if (name == null) {
                Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            } else {
                Room.databaseBuilder(context, AppDatabase::class.java, name)
            }
            return builder
                .addMigrations(*Migrations.ALL)
                .addCallback(object : Callback() {
                    // Base nueva: mismas categorías de vehículo que deja la migración 2 → 3
                    // y el mismo trigger de auditoría que crea la 3 → 4.
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        Migrations.seedVehicleTypes(db)
                        Migrations.createAuditActorTrigger(db)
                    }
                })
                .build()
        }
    }
}
