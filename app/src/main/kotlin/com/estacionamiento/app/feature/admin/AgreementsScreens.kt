package com.estacionamiento.app.feature.admin

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.AgreementEntity
import com.estacionamiento.app.data.db.SpecialTicketEntity
import com.estacionamiento.app.data.repository.AgreementDraft
import com.estacionamiento.app.data.repository.AgreementRepository
import com.estacionamiento.app.data.repository.SpecialTicketDraft
import com.estacionamiento.app.data.repository.SpecialTicketRepository
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.QrCode
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.SpecialTicketMode
import kotlinx.coroutines.launch

private const val DAY_MS = 86_400_000L

fun AgreementKind.label(): String = when (this) {
    AgreementKind.PERCENT_DISCOUNT -> "Descuento %"
    AgreementKind.FIXED_DISCOUNT -> "Descuento fijo"
    AgreementKind.FREE_MINUTES -> "Minutos gratis"
    AgreementKind.AGREED_TARIFF -> "Tarifa acordada"
}

fun SpecialTicketMode.label(): String = when (this) {
    SpecialTicketMode.FLAT_PRICE -> "Precio fijo"
    SpecialTicketMode.FREE -> "Sin cargo"
    SpecialTicketMode.PERCENT_DISCOUNT -> "Descuento %"
}

fun SpecialTicketIssueStatus.label(): String = when (this) {
    SpecialTicketIssueStatus.ACTIVE -> "Vigente"
    SpecialTicketIssueStatus.EXHAUSTED -> "Sin usos"
    SpecialTicketIssueStatus.EXPIRED -> "Vencido"
    SpecialTicketIssueStatus.VOIDED -> "Anulado"
}

private fun AgreementEntity.describe(currency: CurrencySpec): String = when (kind) {
    AgreementKind.PERCENT_DISCOUNT -> formatBasisPoints(value)
    AgreementKind.FIXED_DISCOUNT -> currency.format(Money(value))
    AgreementKind.FREE_MINUTES -> "$value min"
    AgreementKind.AGREED_TARIFF -> "tarifa acordada"
}

private fun SpecialTicketEntity.describe(currency: CurrencySpec): String = when (mode) {
    SpecialTicketMode.FLAT_PRICE -> currency.format(Money(priceMinor))
    SpecialTicketMode.FREE -> "sin cargo"
    SpecialTicketMode.PERCENT_DISCOUNT -> formatBasisPoints(priceMinor)
} + (maxDurationMinutes?.let { " · cubre $it min" } ?: "")

class AgreementsViewModel(private val agreements: AgreementRepository, private val tickets: SpecialTicketRepository) : ViewModel() {
    val allAgreements = agreements.all
    val allTickets = tickets.all
    var error by mutableStateOf<String?>(null)

    fun setActive(id: Long, active: Boolean) = viewModelScope.launch {
        (agreements.setActive(id, active) as? AppResult.Err)?.let { error = it.error.message }
    }

    fun voidTicket(id: Long, reason: String) = viewModelScope.launch {
        error = (tickets.void(id, reason) as? AppResult.Err)?.error?.message
    }
}

/** Convenios (condición de cobro para un grupo) y tickets especiales (código propio con usos y vigencia). */
@Composable
fun AgreementsScreen(currency: CurrencySpec, onEditAgreement: (Long?) -> Unit, onIssueTicket: () -> Unit, onBack: () -> Unit) {
    val vm = appViewModel { AgreementsViewModel(it.agreementRepository, it.specialTicketRepository) }
    val agreements by vm.allAgreements.collectAsState(initial = null)
    val tickets by vm.allTickets.collectAsState(initial = null)
    var shown by remember { mutableStateOf<SpecialTicketEntity?>(null) }

    ScreenScaffold(title = "Convenios y tickets especiales", onBack = onBack) {
        vm.error?.let { MessageCard(it, isError = true) }
        Text("Al cobrar se aplica una sola condición, en este orden: ticket especial, convenio, tarifa.", style = MaterialTheme.typography.bodySmall)

        Text("Convenios", style = MaterialTheme.typography.titleMedium)
        Button(onClick = { onEditAgreement(null) }, modifier = Modifier.fillMaxWidth()) { Text("Nuevo convenio") }
        val a = agreements
        when {
            a == null -> Text("Cargando…")
            a.isEmpty() -> Text("No hay convenios.")
            else -> a.forEach { ag ->
                Card(Modifier.fillMaxWidth().clickable { onEditAgreement(ag.id) }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ag.name, style = MaterialTheme.typography.titleSmall)
                            Text("${ag.kind.label()}: ${ag.describe(currency)}" + (ag.entityName?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                            Text("Vigencia: ${formatDateTime(ag.validFrom)} – ${ag.validTo?.let(::formatDateTime) ?: "sin vencimiento"}", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = ag.active, onCheckedChange = { vm.setActive(ag.id, it) })
                    }
                }
            }
        }

        Text("Tickets especiales", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        Button(onClick = onIssueTicket, modifier = Modifier.fillMaxWidth()) { Text("Emitir ticket especial") }
        val t = tickets
        when {
            t == null -> Text("Cargando…")
            t.isEmpty() -> Text("No hay tickets especiales emitidos.")
            else -> t.forEach { tk ->
                Card(Modifier.fillMaxWidth().clickable { shown = tk }) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${tk.name} · ${tk.status.label()}", style = MaterialTheme.typography.titleSmall)
                        Text(PublicCode.display(tk.validationCode), fontFamily = FontFamily.Monospace)
                        Text(
                            "${tk.mode.label()}: ${tk.describe(currency)} · usos ${tk.usesCount}/${tk.maxUses ?: "∞"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    shown?.let { tk -> TicketDialog(tk, currency, onVoid = { reason -> vm.voidTicket(tk.id, reason); shown = null }, onDismiss = { shown = null }) }
}

@Composable
private fun TicketDialog(tk: SpecialTicketEntity, currency: CurrencySpec, onVoid: (String) -> Unit, onDismiss: () -> Unit) {
    var voiding by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    val canVoid = tk.status != SpecialTicketIssueStatus.VOIDED
    ConfirmDialog(
        title = tk.name,
        text = "Código ${PublicCode.display(tk.validationCode)} · ${tk.status.label()}",
        confirmLabel = if (voiding) "Anular ticket" else "Cerrar",
        confirmEnabled = !voiding || reason.trim().length >= 5,
        onConfirm = { if (voiding) onVoid(reason) else onDismiss() },
        onDismiss = onDismiss,
        extraContent = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (tk.status != SpecialTicketIssueStatus.VOIDED) {
                    QrCode(QrPayload.forSpecial(tk.validationCode), Modifier.widthIn(max = 180.dp).fillMaxWidth())
                }
                LabeledValue("Condición", "${tk.mode.label()}: ${tk.describe(currency)}")
                LabeledValue("Usos", "${tk.usesCount} de ${tk.maxUses ?: "sin límite"}")
                LabeledValue("Desde", formatDateTime(tk.validFrom))
                LabeledValue("Hasta", tk.validTo?.let(::formatDateTime) ?: "sin vencimiento")
                tk.voidReason?.let { Text("Motivo de anulación: $it") }
                if (canVoid && !voiding) OutlinedButton(onClick = { voiding = true }) { Text("Anular este ticket…") }
                if (voiding) OutlinedTextField(reason, { reason = it.take(120) }, label = { Text("Motivo (mín. 5 caracteres)") })
            }
        },
    )
}

class AgreementEditViewModel(
    private val repo: AgreementRepository,
    private val time: TimeSource,
    private val id: Long?,
    private val currency: CurrencySpec,
) : ViewModel() {
    var loaded by mutableStateOf(id == null)
        private set
    var name by mutableStateOf("")
    var entityName by mutableStateOf("")
    var code by mutableStateOf("")
    var kind by mutableStateOf(AgreementKind.PERCENT_DISCOUNT)
    var valueText by mutableStateOf("")
    var agreedTariffId by mutableStateOf<Long?>(null)
    var vehicleTypeId by mutableStateOf<Long?>(null)
    var daysText by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    private var validFrom: Long? = null

    init {
        if (id != null) viewModelScope.launch {
            repo.get(id)?.let { a ->
                name = a.name; entityName = a.entityName.orEmpty(); code = a.code.orEmpty(); kind = a.kind
                agreedTariffId = a.agreedTariffId; vehicleTypeId = a.vehicleTypeId; validFrom = a.validFrom
                valueText = when (a.kind) {
                    AgreementKind.PERCENT_DISCOUNT -> formatBasisPoints(a.value).removeSuffix(" %")
                    AgreementKind.FIXED_DISCOUNT -> currency.toInput(a.value)
                    AgreementKind.FREE_MINUTES -> a.value.toString()
                    AgreementKind.AGREED_TARIFF -> ""
                }
                daysText = a.validTo?.let { ((it - time.nowMillis()).coerceAtLeast(0) / DAY_MS + 1).toString() }.orEmpty()
            }
            loaded = true
        }
    }

    private fun parsedValue(): Long? = when (kind) {
        AgreementKind.PERCENT_DISCOUNT -> parsePercentBasisPoints(valueText)
        AgreementKind.FIXED_DISCOUNT -> currency.parse(valueText)?.minor
        AgreementKind.FREE_MINUTES -> valueText.trim().toLongOrNull()
        AgreementKind.AGREED_TARIFF -> 0
    }

    fun save(onDone: () -> Unit) {
        val value = parsedValue() ?: run { error = "Valor no válido"; return }
        val days = parseOptionalInt(daysText).getOrElse { error = "Los días de vigencia deben ser un número"; return }
        if (days != null && days <= 0) { error = "Los días de vigencia deben ser al menos 1"; return }
        val from = validFrom ?: time.nowMillis()
        viewModelScope.launch {
            val draft = AgreementDraft(
                name, entityName, code, kind, value,
                agreedTariffId.takeIf { kind == AgreementKind.AGREED_TARIFF }, vehicleTypeId, from, validUntil(time.nowMillis(), days),
            )
            when (val r = repo.save(id, draft)) {
                is AppResult.Ok -> onDone()
                is AppResult.Err -> error = r.error.message
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgreementEditScreen(agreementId: Long?, currency: CurrencySpec, onDone: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = appViewModel { AgreementEditViewModel(it.agreementRepository, it.time, agreementId, currency) }
    val tariffs by container.tariffRepository.active.collectAsState(initial = emptyList())
    val types by container.vehicleTypeRepository.active.collectAsState(initial = emptyList())

    ScreenScaffold(title = if (agreementId == null) "Nuevo convenio" else "Editar convenio", onBack = onDone) {
        if (!vm.loaded) { Text("Cargando…"); return@ScreenScaffold }
        vm.error?.let { MessageCard(it, isError = true) }
        OutlinedTextField(vm.name, { vm.name = it.take(60) }, label = { Text("Nombre del convenio") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(vm.entityName, { vm.entityName = it.take(80) }, label = { Text("Empresa o institución (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(vm.code, { vm.code = it.uppercase().take(20) }, label = { Text("Código interno (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text("Tipo de beneficio", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AgreementKind.entries.forEach { k -> FilterChip(vm.kind == k, { vm.kind = k; vm.valueText = "" }, label = { Text(k.label()) }) }
        }
        when (vm.kind) {
            AgreementKind.AGREED_TARIFF -> {
                Text("Tarifa acordada", style = MaterialTheme.typography.titleSmall)
                if (tariffs.isEmpty()) Text("No hay tarifas activas.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    tariffs.forEach { t -> FilterChip(vm.agreedTariffId == t.id, { vm.agreedTariffId = t.id }, label = { Text(t.name) }) }
                }
            }
            else -> OutlinedTextField(
                vm.valueText, { vm.valueText = it.take(12) },
                label = {
                    Text(
                        when (vm.kind) {
                            AgreementKind.PERCENT_DISCOUNT -> "Porcentaje de descuento (0 a 100)"
                            AgreementKind.FIXED_DISCOUNT -> "Monto a descontar"
                            else -> "Minutos gratis"
                        }
                    )
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
        }
        Text("Solo para tipo de vehículo", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(vm.vehicleTypeId == null, { vm.vehicleTypeId = null }, label = { Text("Cualquiera") })
            types.forEach { t -> FilterChip(vm.vehicleTypeId == t.id, { vm.vehicleTypeId = t.id }, label = { Text(t.name) }) }
        }
        OutlinedTextField(
            vm.daysText, { vm.daysText = it.filter(Char::isDigit).take(4) },
            label = { Text("Vigencia en días desde hoy (vacío = sin vencimiento)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { vm.save(onDone) }, modifier = Modifier.fillMaxWidth()) { Text("Guardar convenio") }
    }
}

class SpecialTicketIssueViewModel(private val repo: SpecialTicketRepository, private val time: TimeSource, private val currency: CurrencySpec) : ViewModel() {
    var name by mutableStateOf("")
    var description by mutableStateOf("")
    var mode by mutableStateOf(SpecialTicketMode.FLAT_PRICE)
    var valueText by mutableStateOf("")
    var maxMinutesText by mutableStateOf("")
    var overtimeTariffId by mutableStateOf<Long?>(null)
    var maxUsesText by mutableStateOf("1")
    var daysText by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var issued by mutableStateOf<SpecialTicketEntity?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    fun issue() {
        if (busy || issued != null) return
        val value = when (mode) {
            SpecialTicketMode.FLAT_PRICE -> currency.parse(valueText)?.minor
            SpecialTicketMode.FREE -> 0L
            SpecialTicketMode.PERCENT_DISCOUNT -> parsePercentBasisPoints(valueText)
        } ?: run { error = "Valor no válido"; return }
        val maxMinutes = parseOptionalInt(maxMinutesText).getOrElse { error = "Los minutos deben ser un número"; return }
            .takeIf { mode != SpecialTicketMode.PERCENT_DISCOUNT }
        val maxUses = parseOptionalInt(maxUsesText).getOrElse { error = "Los usos deben ser un número"; return }
        val days = parseOptionalInt(daysText).getOrElse { error = "Los días de vigencia deben ser un número"; return }
        if (days != null && days <= 0) { error = "Los días de vigencia deben ser al menos 1"; return }
        val now = time.nowMillis()
        busy = true
        viewModelScope.launch {
            val draft = SpecialTicketDraft(
                name, description, mode, value, maxMinutes,
                overtimeTariffId.takeIf { maxMinutes != null }, maxUses, now, validUntil(now, days),
            )
            when (val r = repo.issue(draft)) {
                is AppResult.Ok -> { issued = r.value; error = null }
                is AppResult.Err -> error = r.error.message
            }
            busy = false
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpecialTicketIssueScreen(currency: CurrencySpec, onDone: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = appViewModel { SpecialTicketIssueViewModel(it.specialTicketRepository, it.time, currency) }
    val tariffs by container.tariffRepository.active.collectAsState(initial = emptyList())

    ScreenScaffold(title = "Emitir ticket especial", onBack = onDone) {
        val issued = vm.issued
        if (issued != null) {
            MessageCard("Ticket emitido. Al cobrar una estancia, escanéelo o escriba su código en «Condición especial».")
            Text(PublicCode.display(issued.validationCode), style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace)
            QrCode(QrPayload.forSpecial(issued.validationCode), Modifier.widthIn(max = 220.dp).fillMaxWidth())
            LabeledValue("Condición", "${issued.mode.label()}: ${issued.describe(currency)}")
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Listo") }
            return@ScreenScaffold
        }
        vm.error?.let { MessageCard(it, isError = true) }
        OutlinedTextField(vm.name, { vm.name = it.take(60) }, label = { Text("Nombre (p. ej. evento, cortesía)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(vm.description, { vm.description = it.take(120) }, label = { Text("Descripción (opcional)") }, modifier = Modifier.fillMaxWidth())
        Text("Modalidad", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SpecialTicketMode.entries.forEach { m -> FilterChip(vm.mode == m, { vm.mode = m; vm.valueText = "" }, label = { Text(m.label()) }) }
        }
        when (vm.mode) {
            SpecialTicketMode.FLAT_PRICE -> OutlinedTextField(
                vm.valueText, { vm.valueText = it.take(12) }, label = { Text("Precio fijo") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            SpecialTicketMode.PERCENT_DISCOUNT -> OutlinedTextField(
                vm.valueText, { vm.valueText = it.take(6) }, label = { Text("Porcentaje de descuento") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            SpecialTicketMode.FREE -> Text("Sin cargo durante el tiempo cubierto.")
        }
        if (vm.mode != SpecialTicketMode.PERCENT_DISCOUNT) {
            OutlinedTextField(
                vm.maxMinutesText, { vm.maxMinutesText = it.filter(Char::isDigit).take(5) },
                label = { Text("Minutos cubiertos (vacío = sin límite)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            if (vm.maxMinutesText.isNotBlank()) {
                Text("Tiempo excedido se cobra con", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(vm.overtimeTariffId == null, { vm.overtimeTariffId = null }, label = { Text("La tarifa de la estancia") })
                    tariffs.forEach { t -> FilterChip(vm.overtimeTariffId == t.id, { vm.overtimeTariffId = t.id }, label = { Text(t.name) }) }
                }
            }
        }
        OutlinedTextField(
            vm.maxUsesText, { vm.maxUsesText = it.filter(Char::isDigit).take(5) },
            label = { Text("Usos permitidos (vacío = sin límite)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            vm.daysText, { vm.daysText = it.filter(Char::isDigit).take(4) },
            label = { Text("Vigencia en días desde hoy (vacío = sin vencimiento)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = vm::issue, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Emitir") }
    }
}
