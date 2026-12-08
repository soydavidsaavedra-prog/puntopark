package com.estacionamiento.app.feature.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.SyncOperationEntity
import com.estacionamiento.app.data.sync.AuthorUnsent
import com.estacionamiento.app.data.sync.LastSync
import com.estacionamiento.app.data.sync.SyncController
import com.estacionamiento.app.data.sync.SyncTrigger
import com.estacionamiento.app.data.sync.UnsentAlert
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.ServerNotes
import com.estacionamiento.domain.sync.SyncCounts
import com.estacionamiento.domain.sync.SyncReport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class SyncViewModel(
    private val controller: SyncController,
    unsentByAuthor: Flow<List<AuthorUnsent>>,
    problems: Flow<List<SyncOperationEntity>> = flowOf(emptyList()),
) : ViewModel() {
    val isConfigured = controller.isConfigured
    /** Envío obligatorio: sin interruptor, siempre activo. */
    val alwaysOn = controller.alwaysOn && controller.isConfigured
    val enabled: StateFlow<Boolean?> = controller.settings.enabled.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val counts: StateFlow<SyncCounts?> = controller.settings.counts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val lastSync: StateFlow<LastSync?> = controller.settings.lastSync.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    /** Lo que aún se enviará, por autor (la más antigua primero). */
    val byAuthor: StateFlow<List<AuthorUnsent>> = unsentByAuthor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Envíos en conflicto o rechazados, el más nuevo primero. */
    val problems: StateFlow<List<SyncOperationEntity>> = problems.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** null = aún no se consultó; se consulta solo al pedirlo. */
    val reviews = MutableStateFlow<ReviewLookup?>(null)

    fun checkReviews() {
        viewModelScope.launch {
            reviews.value = controller.reviews(problems.value.map { it.operationId })
        }
    }

    fun setEnabled(on: Boolean) {
        viewModelScope.launch { controller.setEnabled(on) }
    }

    fun syncNow() = controller.request(SyncTrigger.MANUAL)

    fun onShown() = controller.request(SyncTrigger.START)
}

/** Texto de una línea para el último resultado. */
internal fun describeLastSync(last: LastSync?, format: (Long) -> String): String {
    if (last == null) return "Aún no se ha intentado enviar."
    val what = when (last.outcome) {
        SyncReport.Outcome.DONE -> "Todo lo pendiente quedó enviado"
        SyncReport.Outcome.RETRY_LATER -> "Envío incompleto; se reintentará solo"
        SyncReport.Outcome.NOT_SIGNED_IN -> "Sin sesión: lo pendiente se envía cuando su autor vuelva a entrar en este teléfono"
        SyncReport.Outcome.BLOCKED -> "Envío detenido; requiere revisión"
    }
    return "$what (${format(last.at)})" + (last.error?.let { ". $it" } ?: "")
}

/** Estado del envío al servidor. No envía nada hasta que alguien lo activa. */
@Composable
fun SyncCard() {
    val vm = appViewModel { SyncViewModel(it.syncController, it.unsentByAuthor, it.syncProblems) }
    val enabled by vm.enabled.collectAsStateWithLifecycle()
    val counts by vm.counts.collectAsStateWithLifecycle()
    val last by vm.lastSync.collectAsStateWithLifecycle()
    val byAuthor by vm.byAuthor.collectAsStateWithLifecycle()
    val problems by vm.problems.collectAsStateWithLifecycle()
    val reviews by vm.reviews.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.onShown() }

    AppCard {
        run {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.Signal, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 10.dp))
                Text(
                    if (vm.alwaysOn) "Envío al servidor" else "Envío al servidor (prueba)",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (vm.alwaysOn) {
                    Text("Siempre activo", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                } else {
                    Switch(
                        checked = enabled == true,
                        enabled = vm.isConfigured && enabled != null,
                        onCheckedChange = { on -> if (on) confirming = true else vm.setEnabled(false) },
                    )
                }
            }
            if (!vm.isConfigured) {
                Text("Esta versión no trae servidor configurado.", style = MaterialTheme.typography.bodySmall)
                return@run
            }
            counts?.let { c ->
                Text(
                    "Por enviar: ${c.pending} · Enviadas: ${c.synced} · Conflictos: ${c.conflicts} · Rechazadas: ${c.rejected}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (c.excluded > 0) {
                    Text(
                        "${c.excluded} operaciones anteriores a la activación quedan solo en este teléfono.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (enabled == true) {
                val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
                // Por autor: cada uno sale solo con su propia sesión.
                byAuthor.forEach { a ->
                    Text("• " + UnsentAlert.describe(a) { fmt.format(Date(it)) }, style = MaterialTheme.typography.bodySmall)
                }
                Text(describeLastSync(last) { fmt.format(Date(it)) }, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = vm::syncNow) { Text("Sincronizar ahora") }
            }
            if (problems.isNotEmpty()) SyncProblems(problems, reviews, vm::checkReviews)
        }
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Activar el envío de prueba") },
            text = {
                Text(
                    "Se enviarán al servidor de desarrollo solo las operaciones que registres desde ahora. " +
                        "Lo que ya está en este teléfono no se envía. Usa únicamente patentes y cobros ficticios: " +
                        "lo enviado no se puede borrar del servidor."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirming = false; vm.setEnabled(true) }) { Text("Activar") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancelar") } },
        )
    }
}

/**
 * Envíos que el servidor dejó en conflicto o rechazó: qué fueron, el motivo y, si se
 * consultó, su estado de revisión. Un conflicto no es un error del teléfono: lo revisa
 * la supervisora o el dueño en el panel.
 */
@Composable
private fun SyncProblems(problems: List<SyncOperationEntity>, reviews: ReviewLookup?, onCheck: () -> Unit) {
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Envíos con problemas", style = MaterialTheme.typography.titleSmall)
        problems.forEach { p ->
            val state = if (p.state == SyncState.CONFLICT) "En conflicto" else "Rechazado"
            Text(
                "• ${ServerNotes.operationLabel(p.type)} (${fmt.format(Date(p.createdAt))}). $state: ${ServerNotes.describe(p.serverNote)}",
                style = MaterialTheme.typography.bodySmall,
            )
            val review = when (reviews) {
                is ReviewLookup.Found -> reviews.byOperation[p.operationId]?.describe() ?: "Revisión no visible con esta sesión"
                else -> null
            }
            review?.let { Text("   Revisión: $it", style = MaterialTheme.typography.bodySmall) }
        }
        if (reviews is ReviewLookup.Unavailable) Text(reviews.reason, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onCheck) { Text("Consultar revisión") }
    }
}
