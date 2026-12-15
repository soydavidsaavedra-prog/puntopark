package com.estacionamiento.domain

import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.backup.BackupInspection
import com.estacionamiento.domain.backup.BackupIdentity
import com.estacionamiento.domain.backup.BackupRules
import com.estacionamiento.domain.backup.BackupVerdict
import com.estacionamiento.domain.config.ServerConfigException
import com.estacionamiento.domain.config.ServerConfigParser
import com.estacionamiento.domain.config.ServerConfigRules
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.tariff.TariffTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Cuentas de trabajadores, configuración del servidor, copias de seguridad y uso de tickets. */
class AccessAndConfigTest {

    // ───────────── Permisos por rol ─────────────

    private val owner = Operator.Member("a0000000-0000-4000-8000-000000000001", "Dueño", StaffRole.OWNER)
    private val supervisor = Operator.Member("a0000000-0000-4000-8000-000000000002", "Supervisora", StaffRole.SUPERVISOR)
    private val employee = Operator.Member("a0000000-0000-4000-8000-000000000003", "Empleado", StaffRole.EMPLOYEE)

    @Test
    fun ownerCanDoEverythingAndOnlyTheOwnerManagesTheTeamAndConfig() {
        Permission.entries.forEach { assertTrue(it.name, AccessPolicy.allows(owner, it)) }
        listOf(supervisor, employee, Operator.Anonymous, Operator.Unlinked).forEach {
            assertFalse(AccessPolicy.allows(it, Permission.MANAGE_TEAM))
        }
        assertFalse(AccessPolicy.allows(supervisor, Permission.EDIT_CONFIG))
        assertFalse(AccessPolicy.allows(supervisor, Permission.RESTORE_BACKUP))
    }

    @Test
    fun ownerOnlyPoliciesAndTheDuplicatePlateException() {
        // Decisiones del dueño (29-10-2026): ticket especial y salida con saldo, solo el dueño.
        listOf(supervisor, employee).forEach {
            assertFalse(AccessPolicy.allows(it, Permission.VOID_SPECIAL_TICKET))
            assertFalse(AccessPolicy.allows(it, Permission.EXIT_WITH_BALANCE))
        }
        // La excepción de matrícula duplicada: supervisora o dueño, nunca el empleado.
        assertTrue(AccessPolicy.allows(supervisor, Permission.AUTHORIZE_DUPLICATE_PLATE))
        assertTrue(AccessPolicy.allows(owner, Permission.AUTHORIZE_DUPLICATE_PLATE))
        assertFalse(AccessPolicy.allows(employee, Permission.AUTHORIZE_DUPLICATE_PLATE))
    }

    @Test
    fun employeesOperateButCannotVoidOrChangeConfiguration() {
        listOf(Permission.REGISTER_ENTRY, Permission.CHECKOUT, Permission.OPERATE_SHIFT, Permission.CORRECT_PLATE, Permission.DOWNLOAD_CONFIG)
            .forEach { assertTrue(it.name, AccessPolicy.allows(employee, it)) }
        listOf(Permission.VOID_STAY, Permission.VOID_PAYMENT, Permission.VOID_SPECIAL_TICKET, Permission.EDIT_CONFIG,
            Permission.RESTORE_BACKUP, Permission.VIEW_REPORTS, Permission.ISSUE_SPECIAL_TICKET)
            .forEach { assertFalse(it.name, AccessPolicy.allows(employee, it)) }
        assertTrue(AccessPolicy.allows(supervisor, Permission.VOID_PAYMENT))
        assertTrue(AccessPolicy.denial(employee, Permission.VOID_PAYMENT)!!.contains("Empleado"))
    }

    @Test
    fun onlySupervisorAndOwnerCloseTheCash() {
        // El empleado abre y opera su caja, pero el arqueo lo hace la supervisora o el dueño.
        assertTrue(AccessPolicy.allows(employee, Permission.OPERATE_SHIFT))
        assertFalse(AccessPolicy.allows(employee, Permission.CLOSE_SHIFT))
        assertTrue(AccessPolicy.allows(supervisor, Permission.CLOSE_SHIFT))
        assertTrue(AccessPolicy.allows(owner, Permission.CLOSE_SHIFT))
        assertEquals(AccessPolicy.CLOSE_BY_SUPERVISOR, AccessPolicy.denial(employee, Permission.CLOSE_SHIFT))
    }

    @Test
    fun withoutAVerifiedAccountNothingIsAllowed() {
        // Prueba 3: sin sesión no se opera, ni en un teléfono nunca vinculado.
        listOf(Operator.Anonymous, Operator.Unlinked).forEach { op ->
            Permission.entries.forEach { assertFalse("$op ${it.name}", AccessPolicy.allows(op, it)) }
            assertTrue(AccessPolicy.denial(op, Permission.REGISTER_ENTRY)!!.contains("Inicia sesión"))
        }
    }

    @Test
    fun onlyVerifiedMembersAreRecordedAsAuthors() {
        assertEquals(employee.userId, AccessPolicy.userRef(employee))
        assertNull(AccessPolicy.userRef(Operator.Anonymous))
        assertNull(AccessPolicy.userRef(Operator.Unlinked))
    }

    // ───────────── Configuración del servidor ─────────────

    private val tariffs = """[
        {"id":"7A000000-0000-4000-8000-0000000000A1","name":"PRUEBA Por hora","active":true},
        {"id":"7a000000-0000-4000-8000-0000000000a2","name":"PRUEBA Antigua","active":false}]"""
    private val versions = """[
        {"tariff_id":"7a000000-0000-4000-8000-0000000000a1","version":1,"mode":"PER_BLOCK","unit_price_clp":900,
         "unit_minutes":60,"fraction_minutes":30,"grace_minutes":5,"grace_mode":"FREE_WITHIN_THEN_FULL",
         "max_amount_clp":null,"max_window_minutes":null,"rounding_step":10,"rounding":"UP",
         "valid_from":"2026-10-20T12:00:00+00:00","valid_to":null},
        {"tariff_id":"7a000000-0000-4000-8000-0000000000a1","version":2,"mode":"PER_BLOCK","unit_price_clp":1000,
         "unit_minutes":60,"fraction_minutes":30,"grace_minutes":5,"grace_mode":"FREE_WITHIN_THEN_FULL",
         "max_amount_clp":8000,"max_window_minutes":1440,"rounding_step":10,"rounding":"UP",
         "valid_from":"2026-10-21T12:00:00.123456+00:00","valid_to":null},
        {"tariff_id":"7a000000-0000-4000-8000-0000000000a2","version":1,"mode":"PER_MINUTE","unit_price_clp":20,
         "unit_minutes":1,"fraction_minutes":1,"grace_minutes":0,"grace_mode":"ALWAYS_DEDUCTED",
         "max_amount_clp":null,"max_window_minutes":null,"rounding_step":1,"rounding":"HALF_UP",
         "valid_from":"2026-10-20T12:00:00+00:00","valid_to":"2026-10-21T12:00:00+00:00"}]"""
    private val methods = """[
        {"id":"8b000000-0000-4000-8000-000000000001","name":"PRUEBA Efectivo","kind":"CASH","active":true,"sort_order":1},
        {"id":"8b000000-0000-4000-8000-000000000002","name":"PRUEBA Tarjeta","kind":"ELECTRONIC","active":true,"sort_order":2}]"""

    @Test
    fun aValidConfigurationKeepsTheLatestVersionOfEachTariff() {
        val c = ServerConfigParser.parse(tariffs, versions, methods)
        assertEquals(2, c.tariffs.size)
        val hourly = c.tariffs.single { it.remoteId == "7a000000-0000-4000-8000-0000000000a1" }
        assertEquals(2, hourly.version)
        assertEquals(1000L, hourly.params.unitPrice.minor)
        assertEquals(8000L, hourly.params.maxAmount!!.minor)
        assertEquals(java.time.Instant.parse("2026-10-21T12:00:00.123Z").toEpochMilli(), hourly.validFrom)
        val old = c.tariffs.single { !it.active }
        assertEquals(TariffMode.PER_MINUTE, old.params.mode)
        assertEquals(PaymentMethodKind.CASH, c.paymentMethods.first().kind)
        // Misma información, otro orden: misma huella. Otro contenido: otra huella.
        assertEquals(c.fingerprint, ServerConfigParser.parse(tariffs, versions.reversedRows(), methods).fingerprint)
        assertNotEquals(c.fingerprint, ServerConfigParser.parse(tariffs, versions.replace("\"unit_price_clp\":1000", "\"unit_price_clp\":1100"), methods).fingerprint)
    }

    @Test
    fun tiersFromTheServerAreReadValidatedAndPartOfTheFingerprint() {
        val general = """[{"id":"7a000000-0000-4000-8000-0000000000b1","name":"General","active":true}]"""
        fun version(tiers: String) = """[{"tariff_id":"7a000000-0000-4000-8000-0000000000b1","version":1,"mode":"PER_BLOCK",
            "unit_price_clp":500,"unit_minutes":20,"fraction_minutes":20,"grace_minutes":2,"grace_mode":"ALWAYS_DEDUCTED",
            "max_amount_clp":null,"max_window_minutes":null,"rounding_step":1,"rounding":"UP",
            "valid_from":"2026-12-14T00:00:00+00:00","valid_to":null$tiers}]"""
        val withTiers = version(""","tiers":[{"up_to_minutes":20,"price_clp":500},{"up_to_minutes":40,"price_clp":800},{"up_to_minutes":60,"price_clp":1500}]""")
        val c = ServerConfigParser.parse(general, withTiers, methods)
        assertEquals("20=500, 40=800, 60=1500", TariffTier.format(c.tariffs.single().params.tiers))
        // Un servidor sin la columna (o con la lista vacía) es una tarifa sin tramos, con la huella de siempre.
        val none = ServerConfigParser.parse(general, version(""), methods)
        assertTrue(none.tariffs.single().params.tiers.isEmpty())
        assertEquals(none.fingerprint, ServerConfigParser.parse(general, version(""","tiers":[]"""), methods).fingerprint)
        assertNotEquals(none.fingerprint, c.fingerprint)
        assertNotEquals(c.fingerprint, ServerConfigParser.parse(general, withTiers.replace("\"price_clp\":800", "\"price_clp\":900"), methods).fingerprint)
        rejects(general, withTiers.replace("\"up_to_minutes\":40", "\"up_to_minutes\":10"), methods, "menor a mayor")
        rejects(general, version(""","tiers":"20=500""""), methods, "tiers")
    }

    @Test
    fun anyInvalidRowRejectsTheWholeDownload() {
        rejects(tariffs, versions.replace("\"PER_BLOCK\",\"unit_price_clp\":900", "\"POR_HORA\",\"unit_price_clp\":900"), methods, "mode")
        rejects(tariffs, versions.replace("\"unit_price_clp\":1000", "\"unit_price_clp\":-1"), methods, "unit_price_clp")
        rejects(tariffs, versions.replace("\"fraction_minutes\":30,\"grace_minutes\":5,\"grace_mode\":\"FREE_WITHIN_THEN_FULL\",\n         \"max_amount_clp\":8000", "\"fraction_minutes\":45,\"grace_minutes\":5,\"grace_mode\":\"FREE_WITHIN_THEN_FULL\",\n         \"max_amount_clp\":8000"), methods, "no es válida")
        rejects(tariffs, versions, methods.replace("\"CASH\"", "\"CHEQUE\""), "kind")
        rejects(tariffs, versions, methods.replace("PRUEBA Tarjeta", "PRUEBA Efectivo"), "mismo nombre")
        rejects(tariffs, "[]", methods, "sin versiones")
        rejects(tariffs, versions, "{\"error\":\"x\"}", "no es una lista")
        rejects(tariffs, versions, "[{\"id\":", "JSON")
        rejects(tariffs, versions.replace("\"valid_from\":\"2026-10-20T12:00:00+00:00\",\"valid_to\":\"2026-10-21", "\"valid_from\":\"ayer\",\"valid_to\":\"2026-10-21"), methods, "fecha")
    }

    @Test
    fun anIncompleteResponseNeverReplacesAWorkingConfiguration() {
        rejects("[]", "[]", methods, "tarifas activas")
        rejects(tariffs, versions, "[]", "métodos de pago activos")
        rejects(tariffs, versions, methods.replace("\"active\":true,\"sort_order\":1", "\"active\":false,\"sort_order\":1").replace("\"active\":true,\"sort_order\":2", "\"active\":false,\"sort_order\":2"), "métodos de pago activos")
    }

    @Test
    fun anOlderVersionOrAnotherCurrencyIsNotApplied() {
        val c = ServerConfigParser.parse(tariffs, versions, methods)
        assertNull(ServerConfigRules.staleError(c, mapOf("7a000000-0000-4000-8000-0000000000a1" to 2)))
        assertTrue(ServerConfigRules.staleError(c, mapOf("7a000000-0000-4000-8000-0000000000a1" to 3))!!.contains("No se cambió nada"))
        assertNull(ServerConfigRules.currencyError("CLP"))
        assertTrue(ServerConfigRules.currencyError("USD")!!.contains("CLP"))
    }

    private fun rejects(t: String, v: String, m: String, expected: String) {
        try {
            ServerConfigParser.parse(t, v, m)
            fail("Se esperaba un rechazo por «$expected»")
        } catch (e: ServerConfigException) {
            assertTrue("«${e.message}» debería mencionar «$expected»", e.message!!.contains(expected))
        }
    }

    /** Invierte el orden de las filas de la lista de versiones sin cambiar su contenido. */
    private fun String.reversedRows(): String {
        val body = trim().removePrefix("[").removeSuffix("]")
        val rows = Regex("\\{[^}]*\\}").findAll(body).map { it.value }.toList()
        return rows.reversed().joinToString(",", "[", "]")
    }

    // ───────────── Copias de seguridad ─────────────

    private fun inspection(
        header: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII),
        version: Int = 4, integrity: String = "ok", tables: Set<String> = BackupRules.REQUIRED_TABLES + "shift",
    ) = BackupInspection(header, 4096, version, integrity, tables, stays = 3, payments = 2, pendingSync = 1)

    @Test
    fun onlyIntactCompatibleBackupsOfThisAppCanBeRestored() {
        assertTrue(BackupRules.verdict(inspection(), 4) is BackupVerdict.Restorable)
        assertTrue((BackupRules.verdict(inspection(version = 3), 4) as BackupVerdict.Restorable).needsMigration)
        assertTrue(BackupRules.verdict(inspection(header = "PK\u0003\u0004 zip file".toByteArray()), 4) is BackupVerdict.Invalid)
        assertTrue(BackupRules.verdict(inspection(integrity = "*** in database main *** Page 3 is never used"), 4) is BackupVerdict.Invalid)
        assertTrue((BackupRules.verdict(inspection(version = 5), 4) as BackupVerdict.Invalid).reason.contains("más nueva"))
        assertTrue(BackupRules.verdict(inspection(version = 2), 4) is BackupVerdict.Invalid)
        assertTrue((BackupRules.verdict(inspection(tables = setOf("stay", "payment")), 4) as BackupVerdict.Invalid).reason.contains("faltan tablas"))
    }

    @Test
    fun restoringNeedsTheExactConfirmationWord() {
        assertTrue(BackupRules.confirmationMatches(" RESTAURAR "))
        assertFalse(BackupRules.confirmationMatches("restaurar"))
        assertFalse(BackupRules.confirmationMatches(""))
    }

    // ───────────── Uso de tickets especiales ─────────────

    @Test
    fun theTicketUsePayloadMatchesTheServerContract() {
        assertEquals(
            """{"useUuid":"u","issueUuid":"t","stayUuid":"s","usedAt":5}""",
            OperationPayloads.specialTicketUsed("u", "t", "s", 5),
        )
    }

    @Test
    fun aBackupNeverMixesTheHistoriesOfTwoPhones() {
        val a = "11111111-1111-4111-8111-111111111111"
        val b = "22222222-2222-4222-8222-222222222222"
        assertEquals(BackupIdentity.KEEP_CURRENT, BackupRules.identity(a, currentHasSentData = true, backupDeviceId = a))
        assertEquals(BackupIdentity.KEEP_CURRENT, BackupRules.identity(a, currentHasSentData = false, backupDeviceId = null))
        // Teléfono nuevo que recupera la copia del perdido: sigue como ese teléfono.
        assertEquals(BackupIdentity.ADOPT_BACKUP, BackupRules.identity(a, currentHasSentData = false, backupDeviceId = b))
        assertEquals(BackupIdentity.FOREIGN_WITH_HISTORY, BackupRules.identity(a, currentHasSentData = true, backupDeviceId = b))
    }
}
