package com.estacionamiento.app.feature.admin

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.ShiftView
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.cash.MoveState
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.AmountHighlight
import com.estacionamiento.app.ui.components.KpiChip
import com.estacionamiento.app.ui.components.MainActionButton
import com.estacionamiento.app.ui.components.QuickAction
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.app.ui.components.formatTime
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.sync.SyncCompatibility
import kotlinx.coroutines.launch

fun CashMovementType.label(): String = when (this) {
    CashMovementType.DEPOSIT -> "Ingreso"
    CashMovementType.WITHDRAWAL -> "Retiro"
    CashMovementType.ADJUSTMENT -> "Ajuste"
    CashMovementType.EXPENSE -> "Gasto"
}

/** Estado frente a la supervisión, en palabras; null si está confirmado. */
internal fun MoveState.label(): String? = when (this) {
    MoveState.CONFIRMED -> null
    MoveState.PENDING_REVIEW -> "En revisión: no cuenta como salida hasta que se apruebe y se confirme."
    MoveState.APPROVED_PENDING_EXECUTION -> "Autorizado; falta confirmar en el panel que el dinero salió."
    MoveState.REJECTED -> "No aprobado: queda registrado con su importe, sin descuento automático."
}

private fun CashMovementType.icon() = when (this) {
    CashMovementType.DEPOSIT -> AppIcons.EntryArrow
    CashMovementType.WITHDRAWAL -> AppIcons.ExitArrow
    CashMovementType.ADJUSTMENT -> AppIcons.Cash
    CashMovementType.EXPENSE -> AppIcons.Ticket
}

/** Tipos que se pueden registrar en esta versión: el gasto, solo cuando el servidor lo recibe. */
internal fun registrableMovementTypes(): List<CashMovementType> =
    CashMovementType.entries.filter { it != CashMovementType.EXPENSE || SyncCompatibility.acceptsCashExpenses }

class ShiftViewModel(private val repo: ShiftRepository, private val currency: CurrencySpec) : ViewModel() {
    val open = repo.open
    val closed = repo.closed
    var view by mutableStateOf<ShiftView?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var info by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    /** Recalcula la cuadratura del turno abierto (pagos y movimientos hasta ahora). */
    fun refresh(shift: ShiftEntity?) = viewModelScope.launch { view = shift?.let { repo.view(it.id) } }

    /**
     * Pregunta al servidor por la revisión de los retiros y gastos en revisión y recalcula.
     * Sin red, el arqueo sigue con lo último que se supo y se avisa.
     */
    fun refreshReviews(shift: ShiftEntity?) = viewModelScope.launch {
        if (shift == null) return@launch
        when (val r = repo.refreshReviews()) {
            is AppResult.Ok -> if (r.value > 0) info = "Revisión de movimientos actualizada."
            is AppResult.Err -> info = "No se pudo consultar la revisión de los movimientos (${r.error.message}). Se muestra lo último que se supo."
        }
        view = repo.view(shift.id)
    }

    fun addMovement(type: CashMovementType, amountText: String, reason: String, onOk: () -> Unit) {
        if (busy) return
        // Un ajuste puede ser negativo: "-500".
        val t = amountText.trim()
        val negative = type == CashMovementType.ADJUSTMENT && t.startsWith("-")
        val amount = currency.parse(t.removePrefix("-"))?.let { if (negative) Money.ZERO - it else it }
        busy = true
        viewModelScope.launch {
            when (val r = repo.addMovement(type, amount, reason)) {
                is AppResult.Ok -> { error = null; info = "Movimiento registrado."; onOk(); refresh(view?.shift) }
                is AppResult.Err -> { error = r.error.message; info = null }
            }
            busy = false
        }
    }
}

/**
 * Caja del turno abierto: cuadratura al momento, ingresos/retiros con motivo y cierre
 * con arqueo. La apertura es la primera pantalla tras iniciar sesión (no se opera sin caja).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShiftScreen(currency: CurrencySpec, onOpenClose: (Long) -> Unit, onBack: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = appViewModel { ShiftViewModel(it.shiftRepository, currency) }
    val open by vm.open.collectAsState(initial = null)
    val closed by vm.closed.collectAsState(initial = emptyList())
    val operator by container.operatorRepository.operator.collectAsState(initial = null)
    var moveType by remember { mutableStateOf<CashMovementType?>(null) }
    LaunchedEffect(open?.id) { vm.refreshReviews(open) }
    fun fmt(minor: Long) = currency.format(Money(minor))

    ScreenScaffold(title = "Caja del turno", onBack = onBack) {
        vm.error?.let { MessageCard(it, isError = true) }
        vm.info?.let { MessageCard(it) }
        val s = open
        if (s == null) {
            Text(OperatingRules.NO_SHIFT)
        } else {
            Text("Caja abierta desde ${formatDateTime(s.openedAt)}" + (s.openedByName?.let { " por $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
            val v = vm.view
            if (v == null) Text("Calculando…") else {
                val sm = v.summary
                // 1. Lo que importa al cerrar, arriba y grande.
                AmountHighlight("Efectivo confirmado esperado en caja", currency.format(sm.expectedCash))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                    KpiChip("Efectivo", currency.format(sm.cashSales), AppIcons.Cash, Modifier.weight(1f))
                    KpiChip("Electrónico", currency.format(sm.electronicSales), AppIcons.Ticket, Modifier.weight(1f))
                }
                // 2. Cuadratura completa.
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LabeledValue("Fondo inicial", currency.format(sm.openingFloat))
                        LabeledValue("Cobros en efectivo", currency.format(sm.cashSales))
                        LabeledValue("Cobros con débito, crédito o transferencia", currency.format(sm.electronicSales))
                        if (!sm.unclassifiedSales.isZero) LabeledValue("Cobros con método sin clasificar", currency.format(sm.unclassifiedSales))
                        LabeledValue("Ingresos de caja", currency.format(sm.deposits))
                        LabeledValue("Retiros confirmados", currency.format(sm.withdrawals))
                        if (!sm.expenses.isZero) LabeledValue("Gastos confirmados", currency.format(sm.expenses))
                        if (!sm.adjustments.isZero) LabeledValue("Ajustes", currency.format(sm.adjustments))
                        if (sm.voidedCount > 0) LabeledValue("Pagos anulados (${sm.voidedCount})", currency.format(sm.voidedAmount))
                        HorizontalDivider()
                        LabeledValue("Efectivo confirmado esperado", currency.format(sm.expectedCash), strong = true)
                        sm.byMethod.forEach { (m, amount) -> LabeledValue("· $m", currency.format(amount)) }
                    }
                }
                // Lo no confirmado va aparte: no cambia el efectivo esperado ni se descuenta a nadie.
                if (!sm.unconfirmedOut.isZero) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Retiros y gastos sin confirmar", style = MaterialTheme.typography.titleSmall)
                            if (!sm.pendingReview.isZero) LabeledValue("En revisión", currency.format(sm.pendingReview))
                            if (!sm.approvedPendingExecution.isZero) LabeledValue("Aprobados, sin ejecución confirmada", currency.format(sm.approvedPendingExecution))
                            if (!sm.rejected.isZero) LabeledValue("No aprobados", currency.format(sm.rejected))
                            Text("No se restan del efectivo esperado ni se descuentan a nadie.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            OutlinedButton(onClick = { vm.refreshReviews(s) }, modifier = Modifier.fillMaxWidth().heightIn(min = Dimens.minTouch)) { Text("Actualizar cuadratura") }
            // 3. Movimientos: botones de acción (antes parecían filtros).
            SectionTitle("Movimientos de caja")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                registrableMovementTypes().forEach { t -> QuickAction(t.label(), t.icon(), { moveType = t }, Modifier.weight(1f)) }
            }
            v?.movements?.forEach { mv ->
                val m = mv.movement
                LabeledValue("${formatTime(m.at)} ${m.type.label()} · ${m.reason}", fmt(m.amountMinor))
                mv.state.label()?.let { st ->
                    Text(st + (m.reviewNote?.let { " Motivo: $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                }
            }
            // 4. Cierre: solo supervisora o dueño; el empleado ve quién lo hace.
            val canClose = operator?.let { AccessPolicy.allows(it, Permission.CLOSE_SHIFT) } == true
            if (canClose) {
                MainActionButton("Cerrar caja (arqueo)", container.shiftSession::startClosing, icon = AppIcons.Cash, enabled = !vm.busy)
            } else {
                MessageCard(
                    "${AccessPolicy.CLOSE_BY_SUPERVISOR} Al terminar tu turno, cierra sesión; la supervisora o el dueño entra con su PIN y hace el arqueo.",
                )
            }
        }

        val op = operator
        val visible = if (op == null) emptyList() else closed.filter { OperatingRules.canViewClose(op, it.userRef) }
        if (visible.isNotEmpty()) {
            Text("Cierres anteriores", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            visible.take(10).forEach { c -> ClosedShiftCard(c, currency) { onOpenClose(c.id) } }
        }
    }

    moveType?.let { type ->
        var amount by remember(type) { mutableStateOf("") }
        var reason by remember(type) { mutableStateOf("") }
        ConfirmDialog(
            title = "Registrar ${type.label().lowercase()}",
            text = if (type == CashMovementType.ADJUSTMENT) "Use un signo menos para un ajuste negativo." else "El motivo queda registrado en la auditoría.",
            confirmLabel = "Registrar", confirmEnabled = !vm.busy && amount.isNotBlank() && reason.trim().length >= 3,
            onConfirm = { vm.addMovement(type, amount, reason) { moveType = null } }, onDismiss = { moveType = null },
            extraContent = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(amount, { amount = it.take(12) }, label = { Text("Importe") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = if (type == CashMovementType.ADJUSTMENT) KeyboardType.Text else KeyboardType.Number))
                    OutlinedTextField(reason, { reason = it.take(120) }, label = { Text("Motivo") })
                }
            },
        )
    }
}

/** Un cierre guardado; al tocarlo se abre su reporte. */
@Composable
fun ClosedShiftCard(c: ShiftEntity, currency: CurrencySpec, onOpen: () -> Unit) {
    fun fmt(minor: Long) = currency.format(Money(minor))
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp)) {
            Text("${formatDateTime(c.openedAt)} – ${c.closedAt?.let(::formatDateTime).orEmpty()}", style = MaterialTheme.typography.bodyMedium)
            c.openedByName?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            LabeledValue("Esperado", c.expectedCashMinor?.let(::fmt).orEmpty())
            LabeledValue("Contado", c.declaredCashMinor?.let(::fmt).orEmpty())
            LabeledValue("Diferencia", c.differenceMinor?.let(::fmt).orEmpty(), strong = (c.differenceMinor ?: 0L) != 0L)
            Text(if (c.closeReport != null) "Ver reporte de cierre" else "Cierre anterior a los reportes (sin reporte guardado)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}
