package com.estacionamiento.app.feature.printer

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.data.db.PrintJobEntity
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.printer.LinkState
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.core.AppResult
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.printer.escpos.EscPos
import com.estacionamiento.printer.escpos.EscPosStatus
import com.estacionamiento.printer.escpos.PaperStatus
import kotlinx.coroutines.launch

fun LinkState.label(): String = when (this) {
    LinkState.Disconnected -> "Desconectada"
    LinkState.Connecting -> "Conectando…"
    is LinkState.Connected -> "Conectada: $description"
    is LinkState.Reconnecting -> "Reconectando (intento $attempt de $maxAttempts)…"
    is LinkState.Failed -> "Error: $message"
}

@Composable
fun PrinterScreen(settings: ParkingSettings, onBack: () -> Unit) {
    val c = LocalAppContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by c.printerSession.state.collectAsState()
    val jobs by c.printService.openJobs.collectAsState(initial = emptyList())
    val log by c.techLog.lines.collectAsState()
    var permissionTick by remember { mutableIntStateOf(0) }
    val hasPermission = remember(permissionTick) { c.bluetooth.hasConnectPermission() }
    val paired = remember(permissionTick) { c.bluetooth.pairedDevices() }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionTick++ }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { block() } finally { busy = false } }
    }

    ScreenScaffold(title = "Tickets e impresora", onBack = onBack) {
        // ---- Estado
        val connected = state is LinkState.Connected
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (connected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text("Impresora", style = MaterialTheme.typography.titleSmall)
                Text(state.label(), style = MaterialTheme.typography.titleMedium)
                if (!c.bluetooth.isAvailable) Text("Este teléfono no tiene Bluetooth.")
                else if (!c.bluetooth.isEnabled) Text("El Bluetooth está desactivado: actívelo en Ajustes.")
            }
        }
        message?.let { MessageCard(it) }

        if (!hasPermission) {
            MessageCard("Falta el permiso «Dispositivos cercanos» para usar la impresora emparejada.", isError = true)
            Button(onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) launcher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }, modifier = Modifier.fillMaxWidth()) { Text("Conceder permiso") }
        }

        // ---- Elección de impresora entre los emparejados
        Text("Dispositivos emparejados", style = MaterialTheme.typography.titleSmall)
        if (hasPermission && paired.isEmpty()) {
            MessageCard("No hay dispositivos emparejados. Empareje la MPT-II en Ajustes → Bluetooth (PIN habitual 0000).")
        }
        paired.forEach { d ->
            Row(
                Modifier.fillMaxWidth().clickable {
                    scope.launch { c.settingsRepository.setPrinterAddress(d.address, d.name) }
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = settings.printerAddress == d.address, onClick = {
                    scope.launch { c.settingsRepository.setPrinterAddress(d.address, d.name) }
                })
                Column {
                    Text((if (d.looksLikeMptii) "★ " else "") + d.name)
                    Text(d.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        TextButton(onClick = { permissionTick++ }) { Text("Actualizar lista") }

        // ---- Conexión
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { run { c.printerSession.connect() } },
                enabled = !busy && settings.printerAddress != null,
                modifier = Modifier.weight(1f),
            ) { Text(if (connected) "Reconectar" else "Conectar") }
            OutlinedButton(onClick = { run { c.printerSession.disconnect() } }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Desconectar") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = {
                run {
                    val id = PublicCode.generate().take(6)
                    val error = c.printService.printTestPage(id)
                    message = if (error == null) {
                        "Página de prueba enviada (ID $id). Compruebe en el papel que aparece el mismo ID: enviar no confirma la impresión."
                    } else "No se pudo enviar: $error"
                }
            }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Página de prueba") }
            OutlinedButton(onClick = {
                run {
                    val paper = c.printerSession.query(EscPos.statusRequest(4))
                    val online = c.printerSession.query(EscPos.statusRequest(1))
                    message = "Estado (interpretación ESC/POS, no confirma impresiones): papel " +
                        when (paper?.let(EscPosStatus::paper) ?: PaperStatus.UNKNOWN) {
                            PaperStatus.OK -> "OK"
                            PaperStatus.NEAR_END -> "casi agotado"
                            PaperStatus.OUT -> "AGOTADO"
                            PaperStatus.UNKNOWN -> "sin respuesta"
                        } + "; impresora " + when (online?.let(EscPosStatus::online)) {
                            true -> "en línea"
                            false -> "fuera de línea"
                            null -> "sin respuesta"
                        } + "."
                }
            }, enabled = !busy && connected, modifier = Modifier.weight(1f)) { Text("Consultar estado") }
        }

        // ---- Cola
        Text("Cola de impresión (${jobs.size})", style = MaterialTheme.typography.titleSmall)
        if (jobs.isEmpty()) Text("Sin trabajos pendientes.", style = MaterialTheme.typography.bodySmall)
        jobs.forEach { item ->
            AppCard(contentPadding = 0.dp) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "${item.plate ?: "—"} · ${item.publicCode?.let(PublicCode::display) ?: ""}",
                        style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace,
                    )
                    PrintJobControls(item.job, onAction = { action -> run { message = action() } })
                }
            }
        }

        // ---- Registro técnico
        TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Ocultar registro técnico" else "Ver registro técnico (${log.size})") }
        if (showLog) {
            OutlinedButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Registro impresora", log.joinToString("\n")))
                message = "Registro copiado al portapapeles."
            }, modifier = Modifier.fillMaxWidth()) { Text("Copiar registro") }
            log.takeLast(60).reversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        }
    }
}

private fun PrintDocumentType.label() = when (this) {
    PrintDocumentType.ENTRY_TICKET -> "Ticket de entrada"
    PrintDocumentType.EXIT_RECEIPT -> "Comprobante de salida"
    PrintDocumentType.TEST_PAGE -> "Página de prueba"
}

/**
 * Estado y acciones de un trabajo de impresión. [onAction] ejecuta la acción y
 * devuelve un mensaje para el operador (o null).
 */
@Composable
fun PrintJobControls(job: PrintJobEntity, onAction: (suspend () -> String?) -> Unit) {
    val service = LocalAppContainer.current.printService
    Text(
        "${job.documentType.label()}${if (job.copyNumber > 1) " · copia ${job.copyNumber}" else ""}",
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        job.status.label,
        style = MaterialTheme.typography.bodyMedium,
        color = when (job.status) {
            PrintStatus.ERROR -> MaterialTheme.colorScheme.error
            PrintStatus.CONFIRMED -> MaterialTheme.colorScheme.secondary
            else -> MaterialTheme.colorScheme.onSurface
        },
    )
    Text(
        "Intentos: ${job.attempts}" + (job.lastAttemptAt?.let { " · último ${formatDateTime(it)}" } ?: ""),
        style = MaterialTheme.typography.bodySmall,
    )
    job.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

    if (job.status in setOf(PrintStatus.PENDING, PrintStatus.ERROR)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { onAction { service.print(job.id).messageOr(null) } }, modifier = Modifier.weight(1f)) { Text("Reintentar envío") }
            TextButton(onClick = { onAction { service.cancel(job.id).messageOr("Trabajo cancelado.") } }) { Text("Cancelar") }
        }
    }
}

private fun <T> AppResult<T>.messageOr(ok: String?): String? = when (this) {
    is AppResult.Ok -> ok
    is AppResult.Err -> error.message
}
