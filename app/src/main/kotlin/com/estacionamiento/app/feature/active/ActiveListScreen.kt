package com.estacionamiento.app.feature.active

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.ActiveStay
import com.estacionamiento.app.data.repository.PausedStay
import com.estacionamiento.app.ui.components.ChoiceOption
import com.estacionamiento.app.ui.components.ChoiceSelector
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.components.StayRow
import com.estacionamiento.app.ui.theme.AppIcons
import androidx.compose.ui.graphics.vector.ImageVector
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.app.ui.components.statusKind
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.app.ui.components.rememberNow
import com.estacionamiento.app.ui.components.shortLabel
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.tariff.DurationFormat
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffSnapshotCodec

@Composable
fun ActiveListScreen(currency: CurrencySpec, onOpen: (Long) -> Unit, onBack: () -> Unit) {
    val repo = LocalAppContainer.current.stayRepository
    val stays by repo.activeWithOrigin.collectAsState(initial = null)
    val paused by repo.paused.collectAsState(initial = emptyList())
    val now = rememberNow()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ActiveFilter.ALL) }

    ScreenScaffold(title = "Vehículos activos", onBack = onBack) {
        ActiveListContent(stays, now, currency, query, { query = it }, filter, { filter = it }, onOpen, paused = paused)
    }
}

internal val ALL_ACTIVE_FILTERS = listOf(
    ChoiceOption(ActiveFilter.ALL, "Todos"),
    ChoiceOption(ActiveFilter.TRUCK, "Camión", AppIcons.Truck),
    ChoiceOption(ActiveFilter.DAILY, "Ticket diario", AppIcons.Calendar),
)

/** Solo las modalidades que usa este cliente; si queda solo «Todos», no se muestra el filtro. */
internal val ACTIVE_FILTERS = ALL_ACTIVE_FILTERS.filter {
    when (it.value) {
        ActiveFilter.TRUCK -> Cliente.USA_CAMION
        ActiveFilter.DAILY -> Cliente.USA_DIARIO
        else -> true
    }
}

/** Búsqueda, filtro por modalidad y filas. Filtrar no cambia ni quita estancias: solo lo que se ve. */
@Composable
internal fun ActiveListContent(
    stays: List<ActiveStay>?,
    now: Long,
    currency: CurrencySpec,
    query: String,
    onQuery: (String) -> Unit,
    filter: ActiveFilter,
    onFilter: (ActiveFilter) -> Unit,
    onOpen: (Long) -> Unit,
    filters: List<ChoiceOption<ActiveFilter>> = ACTIVE_FILTERS,
    paused: List<PausedStay> = emptyList(),
) {
    OutlinedTextField(
        value = query,
        onValueChange = { onQuery(it.uppercase().take(14)) },
        label = { Text("Filtrar por matrícula o código") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (filters.size > 1) ChoiceSelector(filters, selected = filter, onSelect = onFilter)
    val all = stays
    if (all == null) { Text("Cargando…"); return }
    val shown = remember(all, filter, query) { filterActive(all, filter, query) }
    StatusChip(StatusKind.INSIDE, "${shown.size} de ${all.size} vehículo(s) dentro")
    when {
        all.isEmpty() -> MessageCard("No hay vehículos dentro.")
        shown.isEmpty() -> MessageCard("Ningún vehículo dentro coincide con el filtro.")
    }
    val earlier = all.count { it.fromEarlierShift }
    if (earlier > 0) Text("$earlier de un turno anterior: conservan su hora de ingreso y se cobran en esta caja.", style = MaterialTheme.typography.bodySmall)
    shown.forEach { a -> ActiveStayRow(a.stay, a.fromEarlierShift, now, currency) { onOpen(a.stay.id) } }
    if (paused.isNotEmpty()) {
        Text(
            "En pausa por anulación (${paused.size}): no cuentan como dentro y su tiempo está detenido hasta que decidan en el panel.",
            style = MaterialTheme.typography.titleSmall,
        )
        paused.forEach { p -> ActiveStayRow(p.stay, false, now, currency, pausedSince = p.since) { onOpen(p.stay.id) } }
    }
}

/** Icono de la modalidad guardada en la instantánea; null si la tarifa no tiene modalidad. */
internal fun quickModeIcon(mode: TariffQuickMode?): ImageVector? = when (mode) {
    TariffQuickMode.GENERAL -> AppIcons.Car
    TariffQuickMode.TRUCK -> AppIcons.Truck
    TariffQuickMode.DAILY -> AppIcons.Calendar
    null -> null
}

/**
 * Fila compacta de un vehículo dentro: patente, tarifa, tiempo, importe estimado,
 * código y estados. El ticket diario pasado de 24 h no se estima (regla pendiente).
 */
@Composable
internal fun ActiveStayRow(
    stay: StayEntity,
    fromEarlierShift: Boolean,
    currentTime: Long,
    currency: CurrencySpec,
    pausedSince: Long? = null,
    onClick: () -> Unit,
) {
    // En pausa (anulación pedida) el reloj se detiene en la hora del pedido.
    val now = pausedSince ?: currentTime
    val params = remember(stay.tariffSnapshot) { runCatching { TariffSnapshotCodec.decode(stay.tariffSnapshot) }.getOrNull() }
    val minutes = TariffCalculator.durationMinutes(stay.entryAt, maxOf(now, stay.entryAt))
    val pending = params != null && DailyTicket.excessPending(params, minutes)
    val estimate = params?.takeUnless { pending }?.let { p -> runCatching { TariffCalculator.calculate(p, stay.entryAt, maxOf(now, stay.entryAt)) }.getOrNull() }
    StayRow(
        plate = stay.plate,
        elapsed = "${DurationFormat.minutes(estimate?.durationMinutes ?: minutes)} · entrada ${formatDateTime(stay.entryAt)}",
        amount = if (pausedSince != null) "En pausa" else estimate?.let { currency.format(it.total) } ?: if (pending) "Más de 24 h" else "—",
        onClick = onClick,
        modeIcon = quickModeIcon(params?.quickMode),
        modeLabel = params?.name ?: "tarifa ilegible",
    ) {
        Text(PublicCode.display(stay.publicCode), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        // Solo se avisa cuando el ticket no llegó a la impresora (sin etiquetas de confirmación).
        if (stay.printStatus in PRINT_PROBLEMS) StatusChip(stay.printStatus.statusKind(), stay.printStatus.shortLabel())
        if (fromEarlierShift) StatusChip(StatusKind.INFO, "Turno anterior")
        if (pausedSince != null) StatusChip(StatusKind.PENDING, "Anulación pedida")
    }
}

private val PRINT_PROBLEMS = setOf(PrintStatus.PENDING, PrintStatus.ERROR)
