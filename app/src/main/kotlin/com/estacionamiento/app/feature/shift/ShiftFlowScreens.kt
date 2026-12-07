package com.estacionamiento.app.feature.shift

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.estacionamiento.app.ui.LocalAppContainer
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.printer.PrintService
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.BrandLogo
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.AmountHighlight
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.PrimaryActionButton
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.app.ui.components.formatTime
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.cash.CardCheck
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftReportLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Filas del reporte en pantalla: las mismas que se imprimen y se comparten. */
@Composable
fun ReportRowsView(rows: List<ReportRow>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            rows.forEach { row ->
                when (row) {
                    is ReportRow.Title -> Text(row.text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    is ReportRow.Subtitle -> Text(row.text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    is ReportRow.Heading -> Text(row.text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                    is ReportRow.Note -> Text(row.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ReportRow.Separator -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    is ReportRow.Value -> com.estacionamiento.app.ui.components.LabeledValue(row.label, row.value, strong = row.strong)
                }
            }
        }
    }
}

fun reportRows(report: ShiftCloseReport, generatedAt: Long): List<ReportRow> =
    ShiftReportLayout.rows(report, ::formatDateTime, ::formatTime, formatDateTime(generatedAt))

// ───────────── Apertura de caja ─────────────

class OpeningViewModel(private val repo: ShiftRepository, private val currency: CurrencySpec) : ViewModel() {
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    fun open(floatText: String) {
        if (busy) return
        val amount = currency.parse(floatText.trim())
        if (floatText.isBlank() || amount == null) { error = "Indica el fondo inicial en pesos (puede ser 0)."; return }
        busy = true
        viewModelScope.launch {
            when (val r = repo.openShift(amount)) {
                is AppResult.Ok -> error = null
                is AppResult.Err -> error = r.error.message
            }
            busy = false
        }
    }
}

/**
 * Primera pantalla de quien inició sesión y no tiene caja abierta: sin abrir caja
 * no se puede operar. Al abrirla, la app pasa sola al panel.
 */
@Composable
fun OpeningScreen(member: Operator.Member, currency: CurrencySpec, onAccount: () -> Unit, onLastClose: (() -> Unit)?) {
    val vm = appViewModel { OpeningViewModel(it.shiftRepository, currency) }
    var floatText by remember { mutableStateOf("") }
    GateScaffold {
        Text("Hola, ${member.displayName.ifBlank { member.role.label }}", style = MaterialTheme.typography.titleLarge)
        Text("Para empezar a operar, abre la caja con el fondo inicial en efectivo.", style = MaterialTheme.typography.bodyMedium)
        vm.error?.let { MessageCard(it, isError = true) }
        OutlinedTextField(
            floatText, { floatText = it.filter { c -> c.isDigit() }.take(10) },
            label = { Text("Fondo inicial (CLP)") }, singleLine = true,
            supportingText = { Text("Solo efectivo. No cuenta como recaudación.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        UnclassifiedMethodsWarning()
        PrimaryActionButton("Abrir caja", Icons.Filled.Lock, onClick = { vm.open(floatText) }, enabled = !vm.busy)
        if (vm.busy) CircularProgressIndicator()
        onLastClose?.let { TextButton(onClick = it) { Text("Ver el reporte de mi último cierre") } }
        SignOutButton()
        OutlinedButton(onClick = onAccount, modifier = Modifier.fillMaxWidth()) { Text("Cuenta y PIN") }
    }
}

/** Hay una caja abierta de otra persona en este teléfono. */
@Composable
fun ForeignShiftScreen(open: ShiftEntity, canClose: Boolean, onClose: () -> Unit, onAccount: () -> Unit) {
    GateScaffold {
        MessageCard(OperatingRules.foreignShift(com.estacionamiento.domain.access.OpenShiftRef(open.uuid, open.userRef, open.openedByName)), isError = true)
        Text("Abierta el ${formatDateTime(open.openedAt)}.", style = MaterialTheme.typography.bodyMedium)
        if (canClose) {
            PrimaryActionButton("Cerrar esa caja (arqueo)", Icons.Filled.Lock, onClick = onClose)
        } else {
            Text("Pide a una supervisora o al dueño que entre con su PIN y la cierre. No se cierra ni se reasigna sola.", style = MaterialTheme.typography.bodySmall)
        }
        SignOutButton()
        OutlinedButton(onClick = onAccount, modifier = Modifier.fillMaxWidth()) { Text("Cuenta y PIN") }
    }
}

/** Vuelve a la selección de perfil sin cerrar ninguna caja. */
@Composable
private fun SignOutButton() {
    val qa = LocalAppContainer.current.quickAccess ?: return
    val scope = rememberCoroutineScope()
    OutlinedButton(onClick = { scope.launch { qa.lock("cierre_de_sesion") } }, modifier = Modifier.fillMaxWidth()) {
        Text("Cerrar sesión y cambiar de usuario")
    }
}

/**
 * Aviso si hay métodos de pago activos sin clasificar: lo que se cobre con ellos no entra
 * al efectivo esperado hasta que el dueño indique si son efectivo o electrónicos.
 */
@Composable
private fun UnclassifiedMethodsWarning() {
    val pending by LocalAppContainer.current.paymentMethodRepository.unclassified.collectAsStateWithLifecycle(initialValue = emptyList())
    if (pending.isNotEmpty()) {
        MessageCard(
            "Métodos de pago sin clasificar: ${pending.joinToString(", ") { it.name }}. Lo cobrado con ellos no se suma al " +
                "efectivo esperado. El dueño debe marcarlos como efectivo o electrónico en «Tarifas y métodos de pago».",
            isError = true,
        )
    }
}

@Composable
private fun GateScaffold(content: @Composable () -> Unit) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BrandLogo(maxWidth = 220.dp)
            Text(Branding.NAME, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

// ───────────── Cierre con arqueo ─────────────

class CloseShiftViewModel(private val repo: ShiftRepository, val session: ShiftSession) : ViewModel() {
    var preview by mutableStateOf<ShiftCloseReport?>(null)
        private set
    var previewError by mutableStateOf<String?>(null)
        private set

    fun refresh(counted: Money?, note: String, card: Money? = null) = viewModelScope.launch {
        when (val r = repo.preview(counted, note, card)) {
            is AppResult.Ok -> { preview = r.value; previewError = null }
            is AppResult.Err -> previewError = r.error.message
        }
    }

    /** Al entrar al cierre: trae la última revisión de los retiros y gastos (sin red, sigue con lo último sabido). */
    fun refreshReviews(counted: Money?, note: String, card: Money? = null) = viewModelScope.launch {
        repo.refreshReviews()
        refresh(counted, note, card)
    }
}

/**
 * Cierre de caja: resumen completo antes de confirmar, efectivo contado, total de la máquina
 * de tarjeta y nota. Las diferencias no se ajustan solas: quedan registradas y exigen
 * explicación. El total efectivo + tarjeta muestra si es un medio de pago mal elegido.
 */
@Composable
fun CloseShiftScreen(currency: CurrencySpec) {
    val vm = appViewModel { CloseShiftViewModel(it.shiftRepository, it.shiftSession) }
    val state by vm.session.state.collectAsStateWithLifecycle()
    val sessionError by vm.session.error.collectAsStateWithLifecycle()
    var counted by remember { mutableStateOf("") }
    var card by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    val countedMoney = counted.takeIf { it.isNotBlank() }?.let { currency.parse(it.trim()) }
    val cardMoney = card.takeIf { it.isNotBlank() }?.let { currency.parse(it.trim()) }
    LaunchedEffect(Unit) { vm.refreshReviews(countedMoney, note, cardMoney) }
    LaunchedEffect(counted, card, note) { vm.refresh(countedMoney, note, cardMoney) }
    val closing = state == ShiftSession.State.Closing
    val p = vm.preview
    val cashDiff = if (p != null && countedMoney != null) countedMoney.minor - p.expectedCashMinor else null
    val cardDiff = if (p != null && cardMoney != null) cardMoney.minor - p.electronicSalesMinor else null
    val hasDifference = (cashDiff ?: 0L) != 0L || (cardDiff ?: 0L) != 0L

    ScreenScaffold(title = "Cerrar caja", onBack = { if (!closing) vm.session.cancelClosing() }) {
        sessionError?.let { MessageCard(it, isError = true) }
        vm.previewError?.let { MessageCard(it, isError = true) }
        Text(
            "Cuenta el efectivo de la caja y anota el total del cierre de la máquina de tarjeta (débito más crédito).",
            style = MaterialTheme.typography.bodyMedium,
        )
        UnclassifiedMethodsWarning()
        if (p != null && p.unconfirmedOutMinor != 0L) {
            MessageCard(
                "Hay ${currency.format(Money(p.unconfirmedOutMinor))} en retiros o gastos sin confirmar (en revisión, aprobados sin ejecutar " +
                    "o no aprobados). No se restan del efectivo esperado ni se descuentan a nadie: si salieron del cajón, explícalo en la nota.",
            )
        }
        if (p != null && p.unclassifiedSalesMinor != 0L) {
            MessageCard(
                "Hay ${currency.format(Money(p.unclassifiedSalesMinor))} cobrados con métodos sin clasificar: no están en el efectivo esperado. " +
                    "Si alguno es efectivo, pide al dueño que lo clasifique antes de cerrar.",
                isError = true,
            )
        }
        // Lo esperado y la diferencia a la vista mientras se cuenta.
        if (p != null) {
            AmountHighlight(
                "Efectivo esperado en caja",
                currency.format(Money(p.expectedCashMinor)),
                note = countedMoney?.let { "Diferencia con lo contado: ${currency.format(Money(it.minor - p.expectedCashMinor))}" },
            )
        }
        OutlinedTextField(
            counted, { counted = it.filter { c -> c.isDigit() }.take(10) }, label = { Text("Efectivo contado (CLP)") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        if (p != null) {
            AmountHighlight(
                "Tarjeta según el sistema",
                currency.format(Money(p.electronicSalesMinor)),
                note = cardDiff?.let { "Diferencia con la máquina: ${currency.format(Money(it))}" },
            )
        }
        OutlinedTextField(
            card, { card = it.filter { c -> c.isDigit() }.take(10) }, label = { Text("Total máquina de tarjeta (CLP)") },
            supportingText = { Text("Débito más crédito del cierre de la máquina. 0 si no hubo pagos con tarjeta.") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        if (p != null && cashDiff != null && cardDiff != null) {
            val total = cashDiff + cardDiff
            MessageCard(
                "Total efectivo + tarjeta: esperado ${currency.format(Money(p.expectedCashMinor + p.electronicSalesMinor))}, " +
                    "contado ${currency.format(Money(countedMoney!!.minor + cardMoney!!.minor))}, diferencia ${currency.format(Money(total))}. " +
                    CardCheck.verdict(cashDiff, cardDiff),
                isError = total < 0,
            )
        }
        OutlinedTextField(
            note, { note = it.take(200) }, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (hasDifference) "Explicación de la diferencia (obligatoria)" else "Nota (opcional)") },
        )
        if (p != null && countedMoney != null && cardMoney != null) {
            // Resumen previo: el mismo contenido que tendrá el reporte.
            ReportRowsView(reportRows(p, System.currentTimeMillis()).drop(3))
        }
        PrimaryActionButton(
            if (closing) "Cerrando…" else "Revisar y cerrar caja", Icons.Filled.Lock,
            onClick = { confirming = true },
            enabled = !closing && countedMoney != null && cardMoney != null && (!hasDifference || note.trim().length >= 3),
        )
        if (closing) CircularProgressIndicator()
    }

    if (confirming && p != null && countedMoney != null && cardMoney != null) {
        ConfirmDialog(
            title = "¿Cerrar la caja?",
            text = "Efectivo: esperado ${currency.format(Money(p.expectedCashMinor))}, contado ${currency.format(countedMoney)}, " +
                "diferencia ${currency.format(Money(countedMoney.minor - p.expectedCashMinor))}. " +
                "Tarjeta: sistema ${currency.format(Money(p.electronicSalesMinor))}, máquina ${currency.format(cardMoney)}, " +
                "diferencia ${currency.format(Money(cardMoney.minor - p.electronicSalesMinor))}. " +
                "Un turno cerrado no se puede modificar ni reabrir.",
            confirmLabel = "Cerrar caja",
            confirmEnabled = !closing,
            onConfirm = { confirming = false; vm.session.close(countedMoney, note, cardMoney) },
            onDismiss = { confirming = false },
        )
    }
}

// ───────────── Reporte de cierre ─────────────

class CloseReportViewModel(
    private val repo: ShiftRepository,
    private val printer: PrintService,
    private val shiftId: Long,
) : ViewModel() {
    var report by mutableStateOf<ShiftCloseReport?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var info by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            when (val r = repo.closeReport(shiftId)) {
                is AppResult.Ok -> report = r.value
                is AppResult.Err -> error = r.error.message
            }
        }
    }

    fun print() {
        val r = report ?: return
        if (busy) return
        busy = true
        info = null
        viewModelScope.launch {
            when (val res = printer.printShiftReport(r)) {
                is AppResult.Ok -> { error = null; info = "Reporte enviado a la impresora. Revisa que el papel haya salido completo." }
                is AppResult.Err -> error = res.error.message + " Revisa la impresora en «Tickets e impresora»."
            }
            busy = false
        }
    }
}

/**
 * Reporte de un cierre guardado: imprimir en 57 mm o compartir como imagen. Ambos
 * usan el reporte congelado al cerrar, así que muestran los mismos totales.
 */
@Composable
fun CloseReportScreen(shiftId: Long, onBack: () -> Unit, doneLabel: String? = null) {
    val context = LocalContext.current
    val vm = appViewModel { CloseReportViewModel(it.shiftRepository, it.printService, shiftId) }
    val scope = rememberCoroutineScope()
    var pendingPng by remember { mutableStateOf<ByteArray?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val png = pendingPng
        pendingPng = null
        if (uri != null && png != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(png) } != null }.getOrDefault(false)
            }
            if (ok) vm.info = "Imagen guardada en el teléfono." else vm.error = "No se pudo guardar la imagen."
        }
    }
    // Los archivos temporales compartidos se borran al entrar y al salir (si ya pasó el plazo).
    DisposableEffect(Unit) {
        ShiftReportShare.cleanup(context)
        onDispose { ShiftReportShare.cleanup(context) }
    }

    ScreenScaffold(title = "Reporte de cierre", onBack = onBack) {
        vm.info?.let { MessageCard(it) }
        vm.error?.let { MessageCard(it, isError = true) }
        val r = vm.report
        if (r == null) {
            if (vm.error == null) CircularProgressIndicator()
        } else {
            val rows = remember(r) { reportRows(r, System.currentTimeMillis()) }
            PrimaryActionButton("Imprimir reporte", Icons.Filled.Done, onClick = vm::print, enabled = !vm.busy, subtitle = "Papel de 57 mm")
            PrimaryActionButton(
                "Compartir reporte", Icons.Filled.Share, secondary = true, enabled = !vm.busy,
                subtitle = "Imagen para WhatsApp u otra app",
                onClick = {
                    scope.launch {
                        val file = withContext(Dispatchers.Default) {
                            val png = ShiftReportImage.png(ShiftReportImage.render(context, rows))
                            withContext(Dispatchers.IO) { ShiftReportShare.writeTemp(context, ShiftReportShare.fileName(r.shortId), png) }
                        }
                        try {
                            context.startActivity(ShiftReportShare.shareIntent(context, file, "${Branding.NAME} · cierre ${r.shortId}"))
                        } catch (e: ActivityNotFoundException) {
                            vm.error = "No hay ninguna app para compartir la imagen."
                        }
                    }
                },
            )
            TextButton(onClick = {
                scope.launch {
                    pendingPng = withContext(Dispatchers.Default) { ShiftReportImage.png(ShiftReportImage.render(context, rows)) }
                    saveLauncher.launch(ShiftReportShare.fileName(r.shortId))
                }
            }) { Text("Guardar la imagen en el teléfono") }
            if (vm.busy) CircularProgressIndicator()
            ReportRowsView(rows)
        }
        doneLabel?.let { OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text(it) } }
    }
}
