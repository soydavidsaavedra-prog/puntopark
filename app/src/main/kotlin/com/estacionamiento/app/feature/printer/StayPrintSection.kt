package com.estacionamiento.app.feature.printer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.core.AppResult
import com.estacionamiento.domain.model.PrintDocumentType
import kotlinx.coroutines.launch

/**
 * Impresión de una estancia: estado del último ticket, confirmación física por
 * el operador, reintento, reimpresión (mismo código) y comprobante de salida.
 */
@Composable
fun StayPrintSection(stayId: Long, closed: Boolean) {
    val c = LocalAppContainer.current
    val jobsFlow = remember(stayId) { c.printService.jobsForStay(stayId) }
    val jobs by jobsFlow.collectAsState(initial = emptyList())
    val printer by c.printerSession.state.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun act(block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch { try { message = block() } finally { busy = false } }
    }

    AppCard(contentPadding = 0.dp) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Impresión", style = MaterialTheme.typography.titleSmall)
            Text("Impresora: ${printer.label()}", style = MaterialTheme.typography.bodySmall)
            jobs.firstOrNull { it.documentType == PrintDocumentType.ENTRY_TICKET }?.let { job ->
                PrintJobControls(job, onAction = { action -> act(action) })
            }
            if (closed) {
                jobs.firstOrNull { it.documentType == PrintDocumentType.EXIT_RECEIPT }?.let { job ->
                    HorizontalDivider()
                    PrintJobControls(job, onAction = { action -> act(action) })
                }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(
                onClick = { act { (c.printService.reprint(stayId) as? AppResult.Err)?.error?.message } },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Reimprimir ticket (mismo código)") }
            if (closed) {
                OutlinedButton(
                    onClick = { act { (c.printService.printExitReceipt(stayId) as? AppResult.Err)?.error?.message } },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Imprimir comprobante de pago") }
            }
        }
    }
}
