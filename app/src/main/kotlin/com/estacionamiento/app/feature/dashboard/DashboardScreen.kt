package com.estacionamiento.app.feature.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.repository.DashboardRepository
import com.estacionamiento.app.data.repository.DashboardStats
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.data.sync.UnsentAlert
import com.estacionamiento.app.feature.printer.label
import com.estacionamiento.app.printer.LinkState
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.AppTopBar
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.KpiChip
import com.estacionamiento.app.ui.components.MainActionButton
import com.estacionamiento.app.ui.components.QuickAction
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.navigation.Destination
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.access.Operator
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class DashboardViewModel(repository: DashboardRepository) : ViewModel() {
    /** Cifras del turno abierto (el repositorio decide el ámbito, no la pantalla). */
    val stats: StateFlow<DashboardStats?> = repository.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

/** Lo que muestra el inicio, ya resuelto: se arma con los datos reales y se prueba sin la app entera. */
data class HomeState(
    val parkingName: String,
    /** Quién opera (autor de lo que se registra), o null sin cuenta. */
    val operatorLabel: String?,
    val online: Boolean?,
    val inside: String?,
    val collected: String?,
    val shift: String?,
    /** Entradas y salidas del turno, o null sin caja abierta. */
    val shiftLine: String?,
    /** Avisos de la franja (envío, impresora, turno anterior), siempre con texto. */
    val notices: List<Pair<StatusKind, String>>,
    val noTariffs: Boolean,
)

@Composable
fun DashboardScreen(settings: ParkingSettings, onNavigate: (Destination) -> Unit) {
    val vm = appViewModel { DashboardViewModel(it.dashboardRepository) }
    val stats by vm.stats.collectAsStateWithLifecycle()
    val currency = settings.currency
    val container = LocalAppContainer.current
    val printer by container.printerSession.state.collectAsStateWithLifecycle()
    val online by container.online.collectAsStateWithLifecycle()
    val sync = appViewModel { SyncViewModel(it.syncController, it.unsentByAuthor) }
    val syncEnabled by sync.enabled.collectAsStateWithLifecycle()
    val syncCounts by sync.counts.collectAsStateWithLifecycle()
    val unsentByAuthor by sync.byAuthor.collectAsStateWithLifecycle()
    val operator by container.operatorRepository.operator.collectAsStateWithLifecycle(initialValue = null)

    val s = stats
    val notices = buildList {
        if (online == false) add(StatusKind.OFFLINE to "Sin conexión: todo se guarda en el teléfono")
        val c = syncCounts
        if (syncEnabled == true && c != null) {
            add(if (c.pending > 0) StatusKind.SYNC_PENDING to "Por enviar: ${c.pending}" else StatusKind.SYNCED to "Envío al día")
            if (c.conflicts + c.rejected > 0) add(StatusKind.PRINT_ERROR to "Revisar envío: ${c.conflicts + c.rejected}")
            if (UnsentAlert.isStale(unsentByAuthor, container.time.nowMillis())) add(StatusKind.PRINT_ERROR to "Hay operaciones sin enviar hace más de 12 h")
        } else if (syncEnabled == false) {
            add(StatusKind.CLOSED to "Envío al servidor apagado")
        }
        val p = printer
        add((if (p is LinkState.Connected) StatusKind.SYNCED else if (p is LinkState.Failed) StatusKind.PRINT_ERROR else StatusKind.CLOSED) to "Impresora: ${p.label()}")
        if (s != null && s.pendingPrintJobs > 0) add(StatusKind.PENDING to "Tickets por imprimir: ${s.pendingPrintJobs}")
        if (s != null && s.fromEarlierShifts > 0) add(StatusKind.INFO to "${s.fromEarlierShifts} de un turno anterior")
    }
    val state = HomeState(
        parkingName = settings.parkingName,
        operatorLabel = (operator as? Operator.Member)?.let { "${it.displayName} · ${it.role.label}" },
        online = online,
        inside = s?.activeVehicles?.toString(),
        collected = s?.let { currency.format(it.collectedInShift) },
        shift = s?.let { if (it.shiftOpen) "Abierta" else "Cerrada" },
        shiftLine = s?.takeIf { it.shiftOpen }?.let { "Este turno: ${it.entriesInShift} entradas · ${it.exitsInShift} salidas." },
        notices = notices,
        noTariffs = s != null && s.activeTariffs == 0,
    )
    HomeContent(state, onNavigate) { SyncCard() }
}

/** Inicio compacto: cabe sin desplazarse en 360×640 dp; con letra grande se desplaza, nunca corta. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeContent(state: HomeState, onNavigate: (Destination) -> Unit, syncDetail: @Composable () -> Unit = {}) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            // 1. Encabezado compacto: isologo, establecimiento y quién opera.
            AppTopBar(title = state.parkingName, subtitle = state.operatorLabel, modifier = Modifier.statusBarsPadding()) {
                when (state.online) {
                    true -> StatusChip(StatusKind.ONLINE, "En línea")
                    false -> StatusChip(StatusKind.OFFLINE)
                    null -> {}
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(Dimens.space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.space12),
        ) {
            // 2. Indicadores pequeños («…» mientras cargan).
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space8), modifier = Modifier.fillMaxWidth()) {
                KpiChip("Dentro", state.inside, AppIcons.Car, Modifier.weight(1f)) { onNavigate(Destination.ACTIVE) }
                KpiChip("Recaudado", state.collected, AppIcons.Cash, Modifier.weight(1f))
                KpiChip("Caja", state.shift, Icons.Filled.DateRange, Modifier.weight(1f)) { onNavigate(Destination.SHIFT) }
            }
            state.shiftLine?.let {
                Text(
                    "$it «Recaudado» suma solo los pagos confirmados de esta caja.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 3. Acción principal y accesos rápidos.
            MainActionButton("Registrar ingreso", { onNavigate(Destination.ENTRY) }, icon = AppIcons.EntryArrow)
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space8), modifier = Modifier.fillMaxWidth()) {
                // Salida y búsqueda de ticket son la misma pantalla (patente o QR): un solo acceso.
                QuickAction("Salida o ticket", AppIcons.ExitArrow, { onNavigate(Destination.CHECKOUT) }, Modifier.weight(1f))
                QuickAction("Vehículos", Icons.AutoMirrored.Filled.List, { onNavigate(Destination.ACTIVE) }, Modifier.weight(1f))
                QuickAction("Más opciones", Icons.Filled.Menu, { onNavigate(Destination.MENU) }, Modifier.weight(1f))
            }

            // 4. Avisos en una franja.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.space8), verticalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                state.notices.forEach { (kind, text) -> StatusChip(kind, text) }
            }
            if (state.noTariffs) {
                Banner("No hay tarifas activas. Créalas en Menú › Tarifas antes de registrar ingresos.", BannerKind.WARNING)
            }

            // 5. Detalle del envío al servidor (por persona), como antes.
            syncDetail()
            Text("Versión de PRUEBA.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
