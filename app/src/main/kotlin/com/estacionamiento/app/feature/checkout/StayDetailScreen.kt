package com.estacionamiento.app.feature.checkout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.Alignment
import com.estacionamiento.app.ui.components.AmountHighlight
import com.estacionamiento.app.ui.components.AppCard
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TextButton
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.BreakdownLines
import com.estacionamiento.app.ui.components.PlateDisplay
import com.estacionamiento.app.ui.components.PrimaryActionButton
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.tariff.DurationFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.AuthorizationRequestEntity
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.AuthorizationRepository
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationState
import com.estacionamiento.app.data.repository.CheckoutQuote
import com.estacionamiento.app.data.repository.CheckoutReceipt
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.PAUSED_BY_VOID
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.data.repository.PricingChoice
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.feature.printer.StayPrintSection
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.QrCode
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.app.ui.components.rememberNow
import com.estacionamiento.app.ui.components.shortLabel
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.launch
import java.util.UUID

class StayDetailViewModel(
    private val repo: StayRepository,
    val stayId: Long,
    private val authorizations: AuthorizationRepository? = null,
    /** Pide una pasada de envío tras guardar una solicitud. */
    private val requestSync: () -> Unit = {},
    /**
     * Imprime el comprobante de salida apenas se cobra (como el ticket de entrada al
     * registrar). El cobro ya quedó guardado: si la impresión falla, se reintenta a mano.
     */
    private val printExitReceipt: suspend (Long) -> Unit = {},
) : ViewModel() {
    /** Una clave por pantalla de cobro: reintentos o dobles toques no duplican el pago. */
    private val idempotencyKey = UUID.randomUUID().toString()

    var quote by mutableStateOf<CheckoutQuote?>(null)
        private set
    var amountText by mutableStateOf("")
    var methodId by mutableStateOf<Long?>(null)
    var reference by mutableStateOf("")
    var receipt by mutableStateOf<CheckoutReceipt?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    /** Aviso tras pedir una autorización. */
    var notice by mutableStateOf<String?>(null)
        private set

    /** Condición especial elegida antes de calcular: convenio o código de ticket especial. */
    var agreementId by mutableStateOf<Long?>(null)
    var ticketCode by mutableStateOf("")
    private fun choice() = PricingChoice(agreementId, ticketCode.trim().ifEmpty { null })

    /** Congela la hora de salida ahora y calcula lo que se debe. */
    fun startCheckout(currency: CurrencySpec) {
        if (busy) return
        error = null
        viewModelScope.launch {
            when (val r = repo.quote(stayId, System.currentTimeMillis(), currency, choice())) {
                is AppResult.Ok -> { quote = r.value; amountText = currency.toInput(r.value.due.minor) }
                is AppResult.Err -> error = r.error.message
            }
        }
    }

    fun cancelCheckout() { quote = null }

    fun confirm(settings: ParkingSettings) {
        val q = quote ?: return
        val currency = settings.currency
        if (busy || receipt != null) return
        val amount = if (settings.allowPendingBalance) currency.parse(amountText) else q.due
        if (amount == null) { error = "Importe no válido"; return }
        busy = true
        viewModelScope.launch {
            val request = CheckoutRequest(stayId, q.exitAt, amount, methodId, reference, idempotencyKey, choice())
            when (val r = repo.checkout(request, settings.allowPendingBalance, currency)) {
                is AppResult.Ok -> {
                    receipt = r.value; quote = null
                    launch { runCatching { printExitReceipt(stayId) } }
                }
                is AppResult.Err -> { error = r.error.message; quote = null }
            }
            busy = false
        }
    }

    // Anular y corregir ya no se hacen en el acto: se piden y se aplican solo autorizadas.
    fun requestVoid(reason: String) = submit { a -> a.requestStayVoid(stayId, reason) }

    fun requestPaymentVoid(paymentId: Long, reason: String) = submit { a -> a.requestPaymentVoid(paymentId, reason) }

    fun requestPlateCorrection(plate: String, reason: String) = submit { a -> a.requestPlateCorrection(stayId, plate, reason) }

    /** Salida con saldo: la decide el dueño; se usa al cobrar si el saldo no supera [maxText]. */
    fun requestExitWithBalance(maxText: String, reason: String, currency: CurrencySpec) {
        val max = currency.parse(maxText)
        if (max == null || max.minor <= 0) { error = "Indica el saldo máximo que quedaría pendiente"; return }
        submit { a -> a.requestExitWithBalance(stayId, max.minor, reason) }
    }

    fun applyNow(requestId: Long) = viewModelScope.launch {
        val a = authorizations ?: return@launch
        when (val r = a.applyOne(requestId)) {
            is AppResult.Ok -> { error = null; notice = "Autorización aplicada." }
            is AppResult.Err -> error = r.error.message
        }
    }

    private fun submit(block: suspend (AuthorizationRepository) -> AppResult<*>) = viewModelScope.launch {
        val a = authorizations ?: run { error = "Las autorizaciones no están disponibles en esta versión"; return@launch }
        when (val r = block(a)) {
            is AppResult.Ok -> {
                error = null
                notice = "Solicitud guardada. Se envía para que la decidan en el panel; no cambia nada hasta que la autoricen."
                requestSync()
            }
            is AppResult.Err -> error = r.error.message
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StayDetailScreen(stayId: Long, settings: ParkingSettings, onBack: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = appViewModel {
        StayDetailViewModel(
            it.stayRepository, stayId, it.authorizationRepository,
            requestSync = { it.syncController.request(com.estacionamiento.app.data.sync.SyncTrigger.NEW_OPERATION) },
            printExitReceipt = { id -> it.printService.printExitReceipt(id) },
        )
    }
    val requests by container.authorizationRepository.observeForStay(stayId).collectAsState(initial = emptyList())
    val stay by container.stayRepository.observe(stayId).collectAsState(initial = null)
    val pausedMap by container.stayRepository.pausedSince.collectAsState(initial = emptyMap())
    val payments by container.stayRepository.observePayments(stayId).collectAsState(initial = emptyList())
    val methods by container.paymentMethodRepository.active.collectAsState(initial = emptyList())
    val agreements by container.agreementRepository.active.collectAsState(initial = emptyList())
    val operator by container.operatorRepository.operator.collectAsState(initial = null)
    fun can(p: Permission) = operator?.let { AccessPolicy.allows(it, p) } == true
    val currency = settings.currency
    val now = rememberNow()
    var askVoid by remember { mutableStateOf(false) }
    var askCorrect by remember { mutableStateOf(false) }
    var askExitWithBalance by remember { mutableStateOf(false) }
    var voidPaymentId by remember { mutableStateOf<Long?>(null) }
    var specialOpen by rememberSaveable { mutableStateOf(false) }
    var breakdownOpen by rememberSaveable { mutableStateOf(false) }

    ScreenScaffold(title = "Estancia", onBack = onBack) {
        val s = stay
        if (s == null) { Text("Cargando…"); return@ScreenScaffold }

        val pausedAt = pausedMap[s.uuid]
        Header(s, paused = pausedAt != null)
        val receipt = vm.receipt
        if (receipt != null) {
            Banner(
                if (receipt.replayed) "Este cobro ya estaba registrado; no se duplicó." else "Salida registrada.",
                BannerKind.SUCCESS,
            )
        }
        vm.error?.let { MessageCard(it, isError = true) }
        vm.notice?.let { MessageCard(it) }
        if (requests.isNotEmpty()) AuthorizationRequests(requests, onApply = vm::applyNow)

        when (s.status) {
            StayStatus.ACTIVE -> if (pausedAt != null) {
                // Anulación pedida: sin cobro ni tiempo corriendo hasta que la decidan.
                MessageCard(PAUSED_BY_VOID)
                val frozen = TariffCalculator.durationMinutes(s.entryAt, maxOf(pausedAt, s.entryAt))
                Text("Tiempo detenido en ${DurationFormat.minutes(frozen)} (anulación pedida el ${formatDateTime(pausedAt)}).")
            } else {
                val params = remember(s.tariffSnapshot) { TariffSnapshotCodec.decode(s.tariffSnapshot) }
                val pending = DailyTicket.excessPending(params, TariffCalculator.durationMinutes(s.entryAt, maxOf(now, s.entryAt)))
                val live = if (pending) null else runCatching { TariffCalculator.calculate(params, s.entryAt, maxOf(now, s.entryAt)) }.getOrNull()
                // 1. Total y acción principal arriba; el detalle, plegado debajo.
                if (pending) {
                    MessageCard(DailyTicket.EXCESS_PENDING_MESSAGE, isError = true)
                } else if (live != null) {
                    AmountHighlight(
                        "Total si sale ahora",
                        currency.format(live.total),
                        note = "Tiempo: ${DurationFormat.minutes(live.durationMinutes)} · ${params.name}",
                    )
                } else {
                    MessageCard("La hora del teléfono es anterior a la entrada: revísela.", isError = true)
                }
                if (methods.isEmpty()) MessageCard("No hay métodos de pago activos: créalos en Tarifas → Métodos de pago.", isError = true)
                PrimaryActionButton(
                    "Cobrar y registrar salida",
                    AppIcons.Cash,
                    { vm.startCheckout(currency) },
                    enabled = !vm.busy,
                )
                // 2. Condición especial: abierta si ya hay una elegida o si entró con convenio.
                val specialChosen = vm.agreementId != null || vm.ticketCode.isNotBlank() || (s.type == StayType.AGREEMENT && s.agreementId != null)
                Foldable("Convenio o ticket especial", open = specialOpen || specialChosen, onToggle = if (specialChosen) null else ({ specialOpen = !specialOpen })) {
                    Text(
                        "Prioridad: ticket especial, luego convenio, luego tarifa. No se acumulan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (s.type == StayType.AGREEMENT && s.agreementId != null) {
                        Text("Entró como cliente exclusivo (convenio). Su tarifa quedó fijada al ingresar.", style = MaterialTheme.typography.bodyMedium)
                    } else if (agreements.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                            FilterChip(vm.agreementId == null, { vm.agreementId = null }, label = { Text("Sin convenio") })
                            agreements.forEach { a -> FilterChip(vm.agreementId == a.id, { vm.agreementId = a.id }, label = { Text(a.name) }) }
                        }
                    }
                    OutlinedTextField(
                        vm.ticketCode, { vm.ticketCode = it.uppercase().take(16) },
                        label = { Text("Código de ticket especial") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                // 3. Desglose del cobro estimado.
                if (live != null) {
                    Foldable("Desglose y tarifa", open = breakdownOpen, onToggle = { breakdownOpen = !breakdownOpen }) {
                        BreakdownLines(ChargeBreakdown.lines(live, params, currency))
                        Text(ChargeBreakdown.describeTariff(params, currency), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // Cualquiera que opera puede pedirlo; lo decide el panel (dueño, o supervisora si el dueño la habilitó).
                if (can(Permission.CHECKOUT)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Dimens.gap), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { askCorrect = true }, modifier = Modifier.weight(1f).height(Dimens.fieldMinHeight)) { Text("Pedir corrección de matrícula") }
                        OutlinedButton(
                            onClick = { askVoid = true },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.weight(1f).height(Dimens.fieldMinHeight),
                        ) { Text("Pedir anulación") }
                    }
                    // Salida con saldo: el dueño la hace directo; los demás la piden y la decide el dueño.
                    if (settings.allowPendingBalance && !can(Permission.EXIT_WITH_BALANCE)) {
                        OutlinedButton(onClick = { askExitWithBalance = true }, modifier = Modifier.fillMaxWidth().height(Dimens.fieldMinHeight)) {
                            Text("Pedir salida con saldo")
                        }
                    }
                }
            }
            StayStatus.CLOSED -> {
                MessageCard("Estancia cerrada el ${s.exitAt?.let(::formatDateTime)}. Un nuevo escaneo de este ticket no registra otro cobro.")
                AppCard {
                    Text("Cobro registrado", style = MaterialTheme.typography.titleSmall)
                    s.chargeBreakdown?.lines()?.let { BreakdownLines(it) }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    LabeledValue("Pagado", currency.format(com.estacionamiento.core.Money(s.paidMinor)), strong = true)
                    if ((s.balanceMinor ?: 0) > 0) LabeledValue("Saldo pendiente", currency.format(com.estacionamiento.core.Money(s.balanceMinor!!)), strong = true)
                }
            }
            StayStatus.VOIDED -> MessageCard("Estancia anulada. ${s.notes.orEmpty()}", isError = true)
        }

        if (s.status != StayStatus.VOIDED) StayPrintSection(s.id, closed = s.status == StayStatus.CLOSED)
        if (s.status == StayStatus.ACTIVE) {
            AppCard {
                Text("QR del ticket", style = MaterialTheme.typography.titleSmall)
                QrCode(QrPayload.forStay(s.publicCode), Modifier.widthIn(max = 160.dp).fillMaxWidth().align(Alignment.CenterHorizontally))
            }
        }

        if (payments.isNotEmpty()) {
            SectionTitle("Pagos")
            AppCard {
                payments.forEach { p ->
                    val voided = p.status == PaymentStatus.VOIDED
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                        Column(Modifier.weight(1f)) {
                            Text(p.methodName, style = MaterialTheme.typography.bodyMedium)
                            Text(formatDateTime(p.paidAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(currency.format(com.estacionamiento.core.Money(p.amountMinor)), style = MaterialTheme.typography.titleMedium)
                        if (voided) StatusChip(StatusKind.VOIDED) else StatusChip(StatusKind.PAID, "Registrado")
                    }
                    if (voided) {
                        p.voidReason?.let { Text("Motivo: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    } else if (can(Permission.CHECKOUT)) {
                        OutlinedButton(
                            onClick = { voidPaymentId = p.id },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("Pedir anulación del pago") }
                    }
                }
            }
        }
    }

    vm.quote?.let { q ->
        ConfirmDialog(
            title = "Confirmar cobro y salida",
            text = "Salida: ${formatDateTime(q.exitAt)}\n" + (listOfNotNull(q.ticket?.let { "Ticket especial: ${it.name}" }, q.agreement?.let { "Convenio: ${it.name}" }) + q.breakdown()).joinToString("\n") +
                if (!q.alreadyPaid.isZero) "\nYa pagado: ${currency.format(q.alreadyPaid)}" else "",
            confirmLabel = if (q.due.isZero) "Registrar salida" else "Cobrar ${currency.format(q.due)}",
            confirmEnabled = !vm.busy && (q.due.isZero || vm.methodId != null),
            onConfirm = { vm.confirm(settings) },
            onDismiss = vm::cancelCheckout,
            extraContent = {
                if (!q.due.isZero) {
                    Text("Método de pago", style = MaterialTheme.typography.titleSmall)
                    PaymentMethodSelector(methods, vm.methodId) { vm.methodId = it }
                    if (settings.allowPendingBalance) {
                        OutlinedTextField(
                            vm.amountText, { vm.amountText = it },
                            label = { Text("Importe cobrado (el resto queda pendiente)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true,
                        )
                    }
                    OutlinedTextField(vm.reference, { vm.reference = it.take(40) }, label = { Text("Referencia (opcional)") }, singleLine = true)
                }
            },
        )
    }
    if (askVoid) {
        ReasonDialog("Pedir anulación", "Se pide autorización en el panel. Si la autorizan, la estancia queda anulada (no se borra) con este motivo.", "Pedir", null,
            onConfirm = { _, reason -> askVoid = false; vm.requestVoid(reason) }, onDismiss = { askVoid = false })
    }
    voidPaymentId?.let { id ->
        ReasonDialog("Pedir anulación del pago", "Se pide autorización en el panel. Si la autorizan, el pago queda anulado (no se borra) y se recalcula el saldo.", "Pedir", null,
            onConfirm = { _, reason -> voidPaymentId = null; vm.requestPaymentVoid(id, reason) }, onDismiss = { voidPaymentId = null }, minReason = 5)
    }
    if (askCorrect) {
        ReasonDialog("Pedir corrección de matrícula", "Se pide autorización en el panel. Si la autorizan, se corrige y la anterior queda en auditoría.", "Pedir", stay?.plate.orEmpty(),
            onConfirm = { plate, reason -> askCorrect = false; vm.requestPlateCorrection(plate.orEmpty(), reason) }, onDismiss = { askCorrect = false })
    }
    if (askExitWithBalance) {
        ReasonDialog(
            "Pedir salida con saldo",
            "La decide el dueño en el panel. Si la autoriza, al cobrar la salida podrá quedar pendiente hasta este saldo, una sola vez.",
            "Pedir", "", valueLabel = "Saldo máximo pendiente",
            onConfirm = { max, reason -> askExitWithBalance = false; vm.requestExitWithBalance(max.orEmpty(), reason, currency) },
            onDismiss = { askExitWithBalance = false },
        )
    }
}

/** Solicitudes de autorización de esta estancia y su estado. */
@Composable
private fun AuthorizationRequests(list: List<AuthorizationRequestEntity>, onApply: (Long) -> Unit) {
    SectionTitle("Autorizaciones")
    AppCard {
        list.forEach { r ->
            val what = when (r.kind) {
                AuthorizationKind.STAY_VOID -> "Anular la estancia"
                AuthorizationKind.STAY_PLATE_CORRECTION -> "Corregir la matrícula"
                AuthorizationKind.PAYMENT_VOID -> "Anular un pago"
                AuthorizationKind.EXIT_WITH_BALANCE -> "Salida con saldo"
            }
            val kind = when (r.state) {
                AuthorizationState.APPLIED -> StatusKind.PAID
                AuthorizationState.REJECTED, AuthorizationState.FAILED, AuthorizationState.EXPIRED -> StatusKind.VOIDED
                else -> StatusKind.PENDING
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                Column(Modifier.weight(1f)) {
                    Text(what, style = MaterialTheme.typography.bodyMedium)
                    Text("${formatDateTime(r.requestedAt)} · ${r.reason}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                StatusChip(kind, r.state.label)
            }
            (r.decisionNote ?: r.lastError)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (r.state == AuthorizationState.AUTHORIZED && r.expiresAt != null) {
                Text("Vence ${formatDateTime(r.expiresAt)} (24 horas desde que se autorizó).", style = MaterialTheme.typography.bodySmall)
            }
            if (r.state == AuthorizationState.AUTHORIZED && r.kind == AuthorizationKind.EXIT_WITH_BALANCE) {
                Text("Autorizada: se usa al cobrar la salida, con saldo dentro del tope.", style = MaterialTheme.typography.bodySmall)
            } else if (r.state == AuthorizationState.AUTHORIZED) {
                OutlinedButton(onClick = { onApply(r.id) }) { Text("Aplicar ahora") }
            }
        }
    }
}

@Composable
private fun Header(s: StayEntity, paused: Boolean = false) {
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.gap)) {
            PlateDisplay(s.plate)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.End) {
                when (s.status) {
                    StayStatus.ACTIVE -> if (paused) StatusChip(StatusKind.PENDING, "En pausa: anulación pedida") else StatusChip(StatusKind.INSIDE)
                    StayStatus.CLOSED -> StatusChip(StatusKind.CLOSED)
                    StayStatus.VOIDED -> StatusChip(StatusKind.VOIDED)
                }
                if (s.status == StayStatus.CLOSED) {
                    if ((s.balanceMinor ?: 0) > 0) StatusChip(StatusKind.PENDING, "Saldo pendiente") else StatusChip(StatusKind.PAID)
                }
                if (s.printStatus == com.estacionamiento.domain.model.PrintStatus.ERROR) StatusChip(StatusKind.PRINT_ERROR)
            }
        }
        LabeledValue("Código", PublicCode.display(s.publicCode), strong = true)
        LabeledValue("Entrada", formatDateTime(s.entryAt))
        if (s.status == StayStatus.ACTIVE) {
            val open by LocalAppContainer.current.shiftRepository.open.collectAsState(initial = null)
            if (open != null && s.entryShiftRef != open?.uuid) {
                StatusChip(StatusKind.INFO, "Ingresó en un turno anterior: se cobra en esta caja con su tarifa original")
            }
        }
        s.exitAt?.let { LabeledValue("Salida", formatDateTime(it)) }
        LabeledValue("Ticket", s.printStatus.shortLabel())
        if (s.plateRaw != s.plate) LabeledValue("Lectura original", s.plateRaw)
        s.notes?.takeIf { s.status != StayStatus.VOIDED }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Diálogo con motivo obligatorio y, opcionalmente, un valor nuevo (p. ej. la matrícula corregida). */
@Composable
private fun ReasonDialog(
    title: String,
    text: String,
    confirmLabel: String,
    initialValue: String?,
    onConfirm: (String?, String) -> Unit,
    onDismiss: () -> Unit,
    minReason: Int = 3,
    valueLabel: String = "Matrícula correcta",
) {
    var value by remember { mutableStateOf(initialValue) }
    var reason by remember { mutableStateOf("") }
    ConfirmDialog(
        title = title, text = text, confirmLabel = confirmLabel,
        confirmEnabled = reason.trim().length >= minReason && (value == null || value!!.isNotBlank()),
        onConfirm = { onConfirm(value, reason) }, onDismiss = onDismiss,
        extraContent = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                value?.let { v -> OutlinedTextField(v, { value = it.uppercase().take(14) }, label = { Text(valueLabel) }, singleLine = true) }
                OutlinedTextField(reason, { reason = it.take(120) }, label = { Text("Motivo") })
            }
        },
    )
}

/** Sección plegable con título siempre visible. [onToggle] null la deja abierta (hay algo elegido dentro). */
@Composable
private fun Foldable(title: String, open: Boolean, onToggle: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (onToggle != null) {
                TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = Dimens.minTouch)) { Text(if (open) "Ocultar" else "Ver") }
            }
        }
        if (open) content()
    }
}
