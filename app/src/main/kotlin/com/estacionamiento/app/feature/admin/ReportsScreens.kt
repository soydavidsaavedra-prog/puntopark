package com.estacionamiento.app.feature.admin

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.AppContainer
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.repository.HistoryEntry
import com.estacionamiento.app.data.repository.StagedRestore
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.backup.BackupIdentity
import com.estacionamiento.domain.backup.BackupRules
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.report.PeriodReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun StayStatus.label(): String = when (this) {
    StayStatus.ACTIVE -> "Dentro"
    StayStatus.CLOSED -> "Cerrada"
    StayStatus.VOIDED -> "Anulada"
}

private fun PricingSource.label(): String = when (this) {
    PricingSource.TARIFF -> "Tarifa"
    PricingSource.AGREEMENT -> "Convenio"
    PricingSource.SPECIAL_TICKET -> "Ticket especial"
}

// ---------- Historial ----------

class HistoryViewModel(private val c: AppContainer) : ViewModel() {
    var period by mutableStateOf(Period.TODAY)
    var plate by mutableStateOf("")
    var stays by mutableStateOf<List<HistoryEntry>?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun show(r: AppResult<List<HistoryEntry>>) = when (r) {
        is AppResult.Ok -> { stays = r.value; error = null }
        is AppResult.Err -> { stays = emptyList(); error = r.error.message }
    }

    fun loadPeriod(p: Period) {
        period = p; plate = ""
        viewModelScope.launch {
            val (from, to) = p.range(c.time.nowMillis())
            show(c.stayRepository.history(from, to))
        }
    }

    fun searchPlate() = viewModelScope.launch { show(c.stayRepository.searchAllByPlate(plate)) }
}

/** «Caja de Ana · 22/10 08:00»; sin datos del turno en este teléfono, lo dice. */
private fun shiftLabel(ref: String?, shift: ShiftEntity?): String = when {
    ref == null -> "sin caja registrada"
    shift == null -> "caja de otro teléfono"
    else -> "caja de ${shift.openedByName?.takeIf { it.isNotBlank() } ?: "sin nombre"} · ${formatDateTime(shift.openedAt)}"
}

/** Estancias de un período (entradas o salidas en él) o búsqueda por matrícula en todo el historial. */
@Composable
fun HistoryScreen(currency: CurrencySpec, onOpenStay: (Long) -> Unit, onBack: () -> Unit) {
    val vm = appViewModel { HistoryViewModel(it) }
    LaunchedEffect(Unit) { if (vm.stays == null) vm.loadPeriod(vm.period) }

    ScreenScaffold(title = "Historial", onBack = onBack) {
        PeriodChips(vm.period) { vm.loadPeriod(it) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(vm.plate, { vm.plate = it.uppercase().take(14) }, label = { Text("Matrícula (todo el historial)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = { vm.searchPlate() }, enabled = vm.plate.isNotBlank()) { Text("Buscar") }
        }
        vm.error?.let { MessageCard(it, isError = true) }
        val list = vm.stays
        when {
            list == null -> Text("Cargando…")
            list.isEmpty() -> if (vm.error == null) Text("Sin estancias.")
            else -> {
                Text("${list.size} estancias", style = MaterialTheme.typography.bodySmall)
                list.forEach { entry ->
                    val s = entry.stay
                    Card(Modifier.fillMaxWidth().clickable { onOpenStay(s.id) }) {
                        Column(Modifier.padding(12.dp)) {
                            Row {
                                Text(s.plate, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                Text(s.status.label())
                            }
                            Text(
                                "${PublicCode.display(s.publicCode)} · ${formatDateTime(s.entryAt)}" + (s.exitAt?.let { " → ${formatDateTime(it)}" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val extra = listOfNotNull(
                                s.vehicleTypeName,
                                s.pricingSource?.label(),
                                s.totalMinor?.let { "Total ${currency.format(Money(it))}" },
                                s.balanceMinor?.takeIf { it > 0 }?.let { "Saldo ${currency.format(Money(it))}" },
                            )
                            if (extra.isNotEmpty()) Text(extra.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                            Text("Ingreso: ${shiftLabel(s.entryShiftRef, entry.entryShift)}", style = MaterialTheme.typography.bodySmall)
                            if (s.exitAt != null && s.status == StayStatus.CLOSED) {
                                Text("Salida y cobro: ${shiftLabel(s.exitShiftRef, entry.exitShift)}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------- Cierres y reportes ----------

class ReportsViewModel(private val c: AppContainer) : ViewModel() {
    var period by mutableStateOf(Period.TODAY)
    var report by mutableStateOf<PeriodReport?>(null)
        private set
    var error by mutableStateOf<String?>(null)

    fun load(p: Period) {
        period = p
        viewModelScope.launch {
            val (from, to) = p.range(c.time.nowMillis())
            when (val r = c.reportRepository.report(from, to)) {
                is AppResult.Ok -> { report = r.value; error = null }
                is AppResult.Err -> error = r.error.message
            }
        }
    }
}

/**
 * Cierres de caja (cada uno abre su reporte para imprimir o compartir) y, para
 * supervisora y dueño, el resumen del período. Los botones de CSV se quitaron de esta
 * pantalla; la exportación CSV sigue en el código (ReportRepository.exportCsv).
 */
@Composable
fun ReportsScreen(currency: CurrencySpec, onOpenClose: (Long) -> Unit, onBack: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = appViewModel { ReportsViewModel(it) }
    val operator by container.operatorRepository.operator.collectAsState(initial = null)
    val closed by container.shiftRepository.closed.collectAsState(initial = emptyList())
    val op = operator
    val canSeePeriod = op != null && AccessPolicy.allows(op, Permission.VIEW_REPORTS)
    LaunchedEffect(canSeePeriod) { if (canSeePeriod && vm.report == null) vm.load(vm.period) }

    ScreenScaffold(title = "Cierres y reportes", onBack = onBack) {
        Text("Cierres de caja", style = MaterialTheme.typography.titleMedium)
        val visible = if (op == null) emptyList() else closed.filter { OperatingRules.canViewClose(op, it.userRef) }
        if (visible.isEmpty()) Text("Todavía no hay cierres que puedas ver.", style = MaterialTheme.typography.bodySmall)
        visible.forEach { c -> ClosedShiftCard(c, currency) { onOpenClose(c.id) } }

        if (canSeePeriod) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Resumen del período", style = MaterialTheme.typography.titleMedium)
            PeriodChips(vm.period) { vm.load(it) }
            vm.error?.let { MessageCard(it, isError = true) }
            val r = vm.report
            if (r == null) Text("Calculando…") else Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${formatDateTime(r.from)} – ${formatDateTime(r.to - 1)}", style = MaterialTheme.typography.bodySmall)
                    LabeledValue("Entradas", r.entries.toString())
                    LabeledValue("Salidas", r.exits.toString())
                    LabeledValue("Estancias anuladas", r.voidedStays.toString())
                    HorizontalDivider()
                    LabeledValue("Cobrado (pagos vigentes)", currency.format(r.collected), strong = true)
                    r.collectedByMethod.forEach { (m, a) -> LabeledValue("· $m", currency.format(a)) }
                    LabeledValue("Total de salidas", currency.format(r.charged))
                    if (!r.pendingBalance.isZero) LabeledValue("Saldo pendiente", currency.format(r.pendingBalance))
                    if (r.voidedPayments > 0) LabeledValue("Pagos anulados (${r.voidedPayments})", currency.format(r.voidedPaymentsAmount))
                    if (r.entriesByVehicleType.isNotEmpty()) {
                        HorizontalDivider()
                        Text("Entradas por tipo de vehículo", style = MaterialTheme.typography.titleSmall)
                        r.entriesByVehicleType.forEach { (t, n) -> LabeledValue(t, n.toString()) }
                    }
                    if (r.exitsBySource.isNotEmpty()) {
                        HorizontalDivider()
                        Text("Salidas por condición de cobro", style = MaterialTheme.typography.titleSmall)
                        r.exitsBySource.forEach { (s, n) -> LabeledValue(s.label(), n.toString()) }
                    }
                }
            }
        }
    }
}

// ---------- Copia de seguridad ----------

class BackupViewModel(private val c: AppContainer) : ViewModel() {
    var info by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    /** Copia elegida y revisada, a la espera de confirmación. */
    var staged by mutableStateOf<StagedRestore?>(null)
        private set
    var confirmation by mutableStateOf("")
    /** La base se cerró para restaurar: hay que reiniciar la app. */
    var mustRestart by mutableStateOf(false)
        private set

    fun save(uri: Uri, open: (Uri) -> java.io.OutputStream?) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            val out = withContext(Dispatchers.IO) { runCatching { open(uri) }.getOrNull() }
            if (out == null) { error = "No se pudo abrir el archivo de destino"; busy = false; return@launch }
            val r = out.use { c.backupRepository.writeTo(it) }
            when (r) {
                is AppResult.Ok -> { info = "Copia guardada (${r.value / 1024} KB)."; error = null }
                is AppResult.Err -> error = r.error.message
            }
            busy = false
        }
    }

    /** Paso 1: copia el archivo elegido a la carpeta privada y lo revisa. No cambia la base. */
    fun inspect(uri: Uri, open: (Uri) -> java.io.InputStream?) {
        if (busy) return
        busy = true
        info = null; error = null; staged = null; confirmation = ""
        viewModelScope.launch {
            val input = withContext(Dispatchers.IO) { runCatching { open(uri) }.getOrNull() }
            if (input == null) { error = "No se pudo abrir el archivo elegido"; busy = false; return@launch }
            when (val r = input.use { c.restoreRepository.stage(it) }) {
                is AppResult.Ok -> staged = r.value
                is AppResult.Err -> error = r.error.message
            }
            busy = false
        }
    }

    fun cancelRestore() { staged = null; confirmation = "" }

    /** Paso 2: con la palabra de confirmación, guarda la base actual y la reemplaza. */
    fun restore() {
        val s = staged ?: return
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            // El envío en segundo plano no debe escribir mientras se reemplaza la base.
            c.syncController.pause()
            when (val r = c.restoreRepository.restore(s, confirmation)) {
                is AppResult.Ok -> { staged = null; mustRestart = true; info = "Copia restaurada. Copia de la base anterior: ${r.value.safetyCopy.name}." }
                is AppResult.Err -> {
                    error = r.error.message
                    // Si la base ya se había cerrado, la anterior fue repuesta y solo falta reiniciar.
                    if (!c.database.isOpen) mustRestart = true else runCatching { c.syncController.applySetting() }
                }
            }
            busy = false
        }
    }
}

@Composable
fun BackupScreen(canRestore: Boolean, onBack: () -> Unit) {
    val vm = appViewModel { BackupViewModel(it) }
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.save(it) { u -> context.contentResolver.openOutputStream(u, "wt") } }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.inspect(it) { u -> context.contentResolver.openInputStream(u) } }
    }
    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").format(Instant.now().atZone(ZoneId.systemDefault()))

    ScreenScaffold(title = "Copia de seguridad", onBack = if (vm.mustRestart) null else onBack) {
        Text(
            "Guarda una copia completa de la base de datos del teléfono (estancias, pagos, tarifas, turnos, cola de envío y auditoría) " +
                "en la carpeta que elija, por ejemplo Descargas o Google Drive. No se envía a ningún servidor.",
        )
        MessageCard("La copia contiene matrículas y cobros: guárdela en un lugar privado.")
        vm.error?.let { MessageCard(it, isError = true) }
        vm.info?.let { MessageCard(it) }
        if (vm.mustRestart) {
            MessageCard("La app debe reiniciarse para abrir la base restaurada.")
            Button(onClick = { restartApp(context) }, modifier = Modifier.fillMaxWidth()) { Text("Reiniciar la app") }
            return@ScreenScaffold
        }
        Button(onClick = { launcher.launch("respaldo_$stamp.db") }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (vm.busy) "Trabajando…" else "Crear copia de seguridad")
        }

        HorizontalDivider()
        Text("Restaurar una copia", style = MaterialTheme.typography.titleMedium)
        if (!canRestore) {
            Text("Solo el dueño puede restaurar una copia.", style = MaterialTheme.typography.bodySmall)
            return@ScreenScaffold
        }
        val s = vm.staged
        if (s == null) {
            Text(
                "Primero se revisa el archivo (formato, integridad y versión); la base actual no cambia hasta que confirmes.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Elegir copia para restaurar")
            }
        } else {
            val i = s.inspection
            LabeledValue("Estancias en la copia", i.stays.toString())
            LabeledValue("Pagos en la copia", i.payments.toString())
            LabeledValue("Operaciones por enviar en la copia", i.pendingSync.toString())
            LabeledValue("Versión de la copia", i.schemaVersion.toString() + if (s.needsMigration) " (se actualizará al abrirla)" else "")
            if (s.identity == BackupIdentity.ADOPT_BACKUP) {
                MessageCard("La copia es de otro teléfono. Este teléfono nunca envió datos, así que continuará como ese teléfono.")
            }
            MessageCard(
                "Al restaurar, todo lo registrado en este teléfono después de esa copia desaparece del teléfono " +
                    "(antes se guarda una copia de la base actual). Lo que ya llegó al servidor sigue allí. " +
                    "Escribe ${BackupRules.CONFIRMATION_WORD} para confirmar.",
                isError = true,
            )
            OutlinedTextField(vm.confirmation, { vm.confirmation = it }, label = { Text("Confirmación") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(
                onClick = vm::restore,
                enabled = !vm.busy && BackupRules.confirmationMatches(vm.confirmation),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Restaurar esta copia") }
            OutlinedButton(onClick = vm::cancelRestore, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Cancelar") }
        }
    }
}

/** Cierra el proceso y vuelve a abrir la app, que abre la base restaurada desde cero. */
private fun restartApp(context: android.content.Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
    intent?.let { context.startActivity(it) }
    Runtime.getRuntime().exit(0)
}

// ---------- Auditoría ----------

class AuditViewModel(private val c: AppContainer) : ViewModel() {
    var entries by mutableStateOf<List<OperationLogEntity>?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun load() = viewModelScope.launch {
        when (val r = c.reportRepository.latestAudit(300)) {
            is AppResult.Ok -> { entries = r.value; error = null }
            is AppResult.Err -> { entries = emptyList(); error = r.error.message }
        }
    }
}

/** Registro de auditoría local (últimas 300 operaciones). Solo lectura. */
@Composable
fun AuditScreen(onBack: () -> Unit) {
    val vm = appViewModel { AuditViewModel(it) }
    LaunchedEffect(Unit) { vm.load() }
    ScreenScaffold(title = "Registro de auditoría", onBack = onBack) {
        vm.error?.let { MessageCard(it, isError = true) }
        val list = vm.entries
        when {
            list == null -> Text("Cargando…")
            list.isEmpty() -> if (vm.error == null) Text("Sin operaciones registradas.")
            else -> list.forEach { e ->
                Column(Modifier.fillMaxWidth()) {
                    Text("${formatDateTime(e.at)} · ${e.type.name}", style = MaterialTheme.typography.titleSmall)
                    Text(e.details, style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider(Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}
