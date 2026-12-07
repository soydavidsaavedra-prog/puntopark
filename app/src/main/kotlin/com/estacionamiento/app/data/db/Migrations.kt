package com.estacionamiento.app.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Migraciones explícitas entre versiones del esquema. La versión 1 es la
 * inicial (identity hash f63dee4f0a4e5c0876ae76f3b58c76f2, generado en CI a
 * partir del commit 6fc33cb). Cada migración tiene su prueba en
 * `MigrationTest`, que parte del esquema exportado en `app/schemas`.
 */
object Migrations {

    /**
     * v1 → v2: preparación para sincronizar. Solo añade columnas, una tabla e
     * índices; no borra ni reescribe datos existentes (importes, fechas,
     * matrículas y estados quedan intactos).
     *
     * - Crea el identificador del dispositivo (`app_setting.device_id`).
     * - Da a cada estancia y pago existente un UUID aleatorio y el dispositivo.
     * - Usuario y turno quedan en null (pendientes): no se inventan.
     * - Pagos existentes: verificación UNCLASSIFIED; métodos: tipo UNSPECIFIED.
     * - Crea la cola `sync_operation` vacía: los registros anteriores quedan
     *   «solo locales» hasta que se decida cómo enviarlos (ver informe de la Fase 3).
     */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "INSERT OR IGNORE INTO `app_setting` (`key`, `value`, `updatedAt`) " +
                    "VALUES ('$DEVICE_ID_KEY', $UUID_V4_SQL, CAST(strftime('%s','now') AS INTEGER) * 1000)"
            )

            db.execSQL("ALTER TABLE `stay` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `deviceId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `entryUserRef` TEXT")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `entryShiftRef` TEXT")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `exitUserRef` TEXT")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `exitShiftRef` TEXT")
            db.execSQL("UPDATE `stay` SET `uuid` = $UUID_V4_SQL, `deviceId` = $DEVICE_ID_SQL")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_stay_uuid` ON `stay` (`uuid`)")

            db.execSQL("ALTER TABLE `payment` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `payment` ADD COLUMN `deviceId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `payment` ADD COLUMN `userRef` TEXT")
            db.execSQL("ALTER TABLE `payment` ADD COLUMN `shiftRef` TEXT")
            db.execSQL("ALTER TABLE `payment` ADD COLUMN `verification` TEXT NOT NULL DEFAULT 'UNCLASSIFIED'")
            db.execSQL("UPDATE `payment` SET `uuid` = $UUID_V4_SQL, `deviceId` = $DEVICE_ID_SQL")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_payment_uuid` ON `payment` (`uuid`)")

            db.execSQL("ALTER TABLE `payment_method` ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'UNSPECIFIED'")

            db.execSQL("ALTER TABLE `operation_log` ADD COLUMN `actorUserRef` TEXT")
            db.execSQL("ALTER TABLE `operation_log` ADD COLUMN `shiftRef` TEXT")
            db.execSQL("ALTER TABLE `operation_log` ADD COLUMN `deviceId` TEXT")
            db.execSQL("ALTER TABLE `operation_log` ADD COLUMN `operationId` TEXT")
            db.execSQL("UPDATE `operation_log` SET `deviceId` = $DEVICE_ID_SQL")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_operation_log_operationId` ON `operation_log` (`operationId`)")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_operation` (" +
                    "`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `operationId` TEXT NOT NULL, " +
                    "`type` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityUuid` TEXT NOT NULL, `stayUuid` TEXT, " +
                    "`causationOperationId` TEXT, `deviceId` TEXT NOT NULL, `actorUserRef` TEXT, `shiftRef` TEXT, " +
                    "`authorization` TEXT NOT NULL, `schemaVersion` INTEGER NOT NULL, `payload` TEXT NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                    "`lastAttemptAt` INTEGER, `lastError` TEXT, `acknowledgedAt` INTEGER, `serverNote` TEXT)"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_operation_operationId` ON `sync_operation` (`operationId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_operation_state_seq` ON `sync_operation` (`state`, `seq`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_operation_stayUuid` ON `sync_operation` (`stayUuid`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_operation_entityUuid` ON `sync_operation` (`entityUuid`)")
        }
    }

    /**
     * v2 → v3: tipos de vehículo, versiones de tarifa, tickets especiales emitidos,
     * turnos y caja, anulación de pagos. Solo añade tablas, columnas e índices:
     * no cambia importes, fechas, matrículas ni estados existentes.
     *
     * - Las tarifas existentes quedan «para cualquier vehículo», sin cargo inicial ni mínimo.
     * - Se cargan las categorías de vehículo por defecto (solo nombres, sin precios).
     * - Las versiones anteriores de cada tarifa siguen en `operation_log`; el
     *   historial de `tariff_version` se llena desde la próxima edición.
     */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `vehicle_type` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `active` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_vehicle_type_name` ON `vehicle_type` (`name`)")
            seedVehicleTypes(db)

            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `vehicleTypeId` INTEGER")
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `initialAmountMinor` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `minAmountMinor` INTEGER")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_tariff_vehicleTypeId` ON `tariff` (`vehicleTypeId`)")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `tariff_version` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`tariffId` INTEGER NOT NULL, `version` INTEGER NOT NULL, `snapshot` TEXT NOT NULL, " +
                    "`validFrom` INTEGER NOT NULL, `validTo` INTEGER, `createdAt` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`tariffId`) REFERENCES `tariff`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tariff_version_tariffId_version` ON `tariff_version` (`tariffId`, `version`)")

            db.execSQL("ALTER TABLE `agreement` ADD COLUMN `code` TEXT")
            db.execSQL("ALTER TABLE `agreement` ADD COLUMN `entityName` TEXT")
            db.execSQL("ALTER TABLE `agreement` ADD COLUMN `vehicleTypeId` INTEGER")

            db.execSQL("ALTER TABLE `special_ticket` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `special_ticket` ADD COLUMN `status` TEXT NOT NULL DEFAULT 'ACTIVE'")
            db.execSQL("ALTER TABLE `special_ticket` ADD COLUMN `voidReason` TEXT")
            db.execSQL("UPDATE `special_ticket` SET `uuid` = $UUID_V4_SQL")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_special_ticket_uuid` ON `special_ticket` (`uuid`)")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `special_ticket_use` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`ticketId` INTEGER NOT NULL, `stayId` INTEGER NOT NULL, `usedAt` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`ticketId`) REFERENCES `special_ticket`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT , " +
                    "FOREIGN KEY(`stayId`) REFERENCES `stay`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_special_ticket_use_ticketId_stayId` ON `special_ticket_use` (`ticketId`, `stayId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_special_ticket_use_stayId` ON `special_ticket_use` (`stayId`)")

            db.execSQL("ALTER TABLE `stay` ADD COLUMN `vehicleTypeId` INTEGER")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `vehicleTypeName` TEXT")
            db.execSQL("ALTER TABLE `stay` ADD COLUMN `pricingSource` TEXT")

            db.execSQL("ALTER TABLE `payment` ADD COLUMN `voidedAt` INTEGER")
            db.execSQL("ALTER TABLE `payment` ADD COLUMN `voidReason` TEXT")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `shift` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`uuid` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `status` TEXT NOT NULL, `openedAt` INTEGER NOT NULL, " +
                    "`openingFloatMinor` INTEGER NOT NULL, `closedAt` INTEGER, `expectedCashMinor` INTEGER, " +
                    "`declaredCashMinor` INTEGER, `differenceMinor` INTEGER, `closeNote` TEXT, `userRef` TEXT)"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_shift_uuid` ON `shift` (`uuid`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_shift_status` ON `shift` (`status`)")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `cash_movement` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`uuid` TEXT NOT NULL, `shiftId` INTEGER NOT NULL, `type` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, " +
                    "`reason` TEXT NOT NULL, `at` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`shiftId`) REFERENCES `shift`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_cash_movement_uuid` ON `cash_movement` (`uuid`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_cash_movement_shiftId` ON `cash_movement` (`shiftId`)")
        }
    }

    /**
     * v3 → v4: cuentas de trabajadores, configuración del servidor y uso de tickets.
     * Solo añade columnas, un índice y un trigger; no cambia datos existentes.
     *
     * - `tariff.remoteUuid` / `remoteVersion` y `payment_method.remoteUuid`: enlace con la
     *   fila del servidor de la que vino la configuración (null = creada en el teléfono).
     * - `special_ticket_use.uuid`: identidad global de cada uso, para enviarlo una sola vez.
     *   Los usos existentes reciben un UUID, pero no se encolan: ocurrieron antes de que
     *   el servidor los conociera, igual que el resto de lo anterior a la línea base.
     * - Trigger de auditoría: cada fila nueva de `operation_log` sin autor toma al
     *   trabajador con sesión verificada en el teléfono, si lo hay.
     */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `remoteUuid` TEXT")
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `remoteVersion` INTEGER")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tariff_remoteUuid` ON `tariff` (`remoteUuid`)")
            db.execSQL("ALTER TABLE `payment_method` ADD COLUMN `remoteUuid` TEXT")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_payment_method_remoteUuid` ON `payment_method` (`remoteUuid`)")
            db.execSQL("ALTER TABLE `special_ticket_use` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
            db.execSQL("UPDATE `special_ticket_use` SET `uuid` = $UUID_V4_SQL WHERE `uuid` = ''")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_special_ticket_use_uuid` ON `special_ticket_use` (`uuid`)")
            createAuditActorTrigger(db)
        }
    }

    /** Clave de `app_setting` con el UUID del trabajador verificado; vacía = sin sesión. */
    const val OPERATOR_USER_KEY = "operator_user_id"

    /** Se crea al migrar y al crear una base nueva (Room no gestiona triggers). */
    fun createAuditActorTrigger(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TRIGGER IF NOT EXISTS `operation_log_actor` AFTER INSERT ON `operation_log` " +
                "WHEN NEW.`actorUserRef` IS NULL BEGIN " +
                "UPDATE `operation_log` SET `actorUserRef` = (SELECT NULLIF(`value`, '') FROM `app_setting` " +
                "WHERE `key` = '$OPERATOR_USER_KEY') WHERE `id` = NEW.`id`; END"
        )
    }

    /** Categorías iniciales (editables). Se usan al migrar y al crear una base nueva. */
    val DEFAULT_VEHICLE_TYPES = listOf("Automóvil", "Motocicleta", "Camioneta", "Camión", "Otro")

    fun seedVehicleTypes(db: SupportSQLiteDatabase) {
        DEFAULT_VEHICLE_TYPES.forEachIndexed { i, name ->
            db.execSQL(
                "INSERT OR IGNORE INTO `vehicle_type` (`name`, `active`, `sortOrder`, `createdAt`, `updatedAt`) " +
                    "VALUES (?, 1, ?, CAST(strftime('%s','now') AS INTEGER) * 1000, CAST(strftime('%s','now') AS INTEGER) * 1000)",
                arrayOf<Any>(name, i),
            )
        }
    }

    /**
     * v4 → v5: el cierre de caja guarda quién abrió y quién cerró, y el reporte de
     * cierre congelado. Solo agrega columnas; los turnos existentes quedan sin reporte.
     */
    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `shift` ADD COLUMN `openedByName` TEXT")
            db.execSQL("ALTER TABLE `shift` ADD COLUMN `closedByRef` TEXT")
            db.execSQL("ALTER TABLE `shift` ADD COLUMN `closedByName` TEXT")
            db.execSQL("ALTER TABLE `shift` ADD COLUMN `closeReport` TEXT")
        }
    }

    /**
     * v5 → v6: modalidad rápida de cada tarifa. Solo agrega una columna; las tarifas
     * existentes quedan sin modalidad (se eligen a mano, como hasta ahora) y las
     * estancias abiertas conservan su instantánea.
     */
    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `quickMode` TEXT")
        }
    }

    /**
     * v6 → v7: estado de cada movimiento de caja frente a la supervisión (reglas del dueño
     * del 28-10-2026). Solo agrega columnas nulas: los movimientos existentes quedan sin
     * dato y se cuentan como hasta ahora (confirmados); los cierres guardados no cambian.
     */
    val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `cash_movement` ADD COLUMN `registeredByStaff` INTEGER")
            db.execSQL("ALTER TABLE `cash_movement` ADD COLUMN `reviewDecision` TEXT")
            db.execSQL("ALTER TABLE `cash_movement` ADD COLUMN `reviewNote` TEXT")
            db.execSQL("ALTER TABLE `cash_movement` ADD COLUMN `executed` INTEGER")
        }
    }

    /**
     * v7 → v8: solicitudes de autorización (anular, corregir matrícula, anular pago). Solo
     * crea una tabla vacía: nada de lo registrado cambia.
     */
    val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `authorization_request` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`uuid` TEXT NOT NULL, `kind` TEXT NOT NULL, `stayId` INTEGER NOT NULL, `stayUuid` TEXT NOT NULL, " +
                    "`paymentId` INTEGER, `paymentUuid` TEXT, `reason` TEXT NOT NULL, `payload` TEXT NOT NULL, " +
                    "`requesterRef` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `requestedAt` INTEGER NOT NULL, " +
                    "`state` TEXT NOT NULL, `decisionNote` TEXT, `lastError` TEXT, `appliedOperationId` TEXT, " +
                    "`updatedAt` INTEGER NOT NULL)"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_authorization_request_uuid` ON `authorization_request` (`uuid`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_authorization_request_stayId` ON `authorization_request` (`stayId`)")
        }
    }

    /**
     * v8 → v9: vencimiento de cada solicitud de autorización (24 horas desde que se pidió o
     * desde que se autorizó, hora del servidor). Solo agrega una columna vacía: se llena en la
     * próxima consulta al servidor.
     */
    val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `authorization_request` ADD COLUMN `expiresAt` INTEGER")
        }
    }

    /**
     * v9 → v10: tramos de tarifa (p. ej. 0-20 min $500, 21-40 min $800). Solo agrega una
     * columna vacía: las tarifas existentes quedan sin tramos y cobran igual que antes.
     */
    val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `tariff` ADD COLUMN `tiers` TEXT")
        }
    }

    val ALL: Array<Migration> = arrayOf(
        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
        MIGRATION_9_10,
    )

    const val DEVICE_ID_KEY = "device_id"

    private const val DEVICE_ID_SQL = "(SELECT `value` FROM `app_setting` WHERE `key` = '$DEVICE_ID_KEY')"

    /** UUID v4 aleatorio en SQL (evaluado por fila), mismo formato que [com.estacionamiento.core.Uuids]. */
    private const val UUID_V4_SQL =
        "(lower(hex(randomblob(4))) || '-' || lower(hex(randomblob(2))) || '-4' || " +
            "substr(lower(hex(randomblob(2))), 2) || '-' || substr('89ab', 1 + (abs(random()) % 4), 1) || " +
            "substr(lower(hex(randomblob(2))), 2) || '-' || lower(hex(randomblob(6))))"
}
