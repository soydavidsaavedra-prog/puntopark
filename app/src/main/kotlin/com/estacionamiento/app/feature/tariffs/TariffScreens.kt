package com.estacionamiento.app.feature.tariffs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.repository.toParams
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.DurationFormat
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffTier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// ---------------------------------------------------------------- Lista

@Composable
fun TariffListScreen(
    currency: CurrencySpec,
    onEdit: (Long?) -> Unit,
    onPaymentMethods: () -> Unit,
    onBack: () -> Unit,
) {
    val repo = com.estacionamiento.app.ui.LocalAppContainer.current.tariffRepository
    val defaults = com.estacionamiento.app.ui.LocalAppContainer.current.defaultsRepository
    val tariffs by repo.all.collectAsState(initial = null)
    val defaultsLoaded by defaults.loaded.collectAsState(initial = true)
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var seedReport by remember { mutableStateOf<String?>(null) }
    var confirmSeed by remember { mutableStateOf(false) }

    ScreenScaffold(
        title = "Tarifas",
        onBack = onBack,
        floatingActionButton = {
            if (!FROM_PANEL) {
                ExtendedFloatingActionButton(onClick = { onEdit(null) }, icon = { Icon(Icons.Filled.Add, null) }, text = { Text("Nueva tarifa") })
            }
        },
    ) {
        if (FROM_PANEL) {
            MessageCard(FROM_PANEL_NOTE)
        } else {
            Text(
                "Las tarifas no se borran: se desactivan. Editar una tarifa solo afecta a ingresos posteriores.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(onClick = onPaymentMethods, modifier = Modifier.fillMaxWidth()) { Text("Métodos de pago") }
        if (!defaultsLoaded && !FROM_PANEL) {
            OutlinedButton(onClick = { confirmSeed = true }, modifier = Modifier.fillMaxWidth()) { Text("Cargar tarifas confirmadas") }
        }
        seedReport?.let { MessageCard(it) }
        error?.let { MessageCard(it, isError = true) }
        val list = tariffs
        when {
            list == null -> Text("Cargando…")
            list.isEmpty() && FROM_PANEL -> MessageCard("Aún no llegan las tarifas del panel. Revisa la conexión.")
            list.isEmpty() -> MessageCard("Aún no hay tarifas. Crea la primera con «Nueva tarifa».")
            FROM_PANEL -> list.forEach { t -> TariffRow(t, currency, onClick = null, onToggle = null) }
            else -> list.forEach { t ->
                TariffRow(t, currency, onClick = { onEdit(t.id) }, onToggle = { active ->
                    scope.launch {
                        (repo.setActive(t.id, active) as? AppResult.Err)?.let { error = it.error.message }
                    }
                })
            }
        }
        Spacer(Modifier.height(72.dp)) // espacio para el botón flotante
    }

    if (confirmSeed) {
        ConfirmDialog(
            title = "¿Cargar tarifas confirmadas?",
            text = "Se crean solo las que falten: " +
                ConfirmedDefaults.BASES.joinToString("; ") { "${it.name} ${ChargeBreakdown.describeTariff(it, currency)}" } +
                "; métodos ${ConfirmedDefaults.METHODS.joinToString(" y ") { it.first }}. " +
                "No se modifica ninguna tarifa ni método existente. Después puedes editarlas.",
            confirmLabel = "Cargar",
            onConfirm = {
                confirmSeed = false
                scope.launch {
                    when (val r = defaults.loadConfirmed()) {
                        is AppResult.Ok -> seedReport = r.value.describe()
                        is AppResult.Err -> error = r.error.message
                    }
                }
            },
            onDismiss = { confirmSeed = false },
        )
    }
}

private fun com.estacionamiento.app.data.repository.SeedResult.describe(): String = buildString {
    if (!ran) { append("Las tarifas confirmadas ya se habían cargado en este teléfono; no se cambió nada."); return@buildString }
    append(if (createdTariffs.isEmpty()) "No se creó ninguna tarifa." else "Tarifas creadas: ${createdTariffs.joinToString(", ")}.")
    if (createdMethods.isNotEmpty()) append(" Métodos creados: ${createdMethods.joinToString(", ")}.")
    skipped.forEach { append("\n• ").append(it) }
}

@Composable
private fun TariffRow(t: TariffEntity, currency: CurrencySpec, onClick: (() -> Unit)?, onToggle: ((Boolean) -> Unit)?) {
    AppCard(onClick = onClick, contentPadding = 0.dp) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.name, style = MaterialTheme.typography.titleMedium)
                Text(ChargeBreakdown.describeTariff(t.toParams(), currency), style = MaterialTheme.typography.bodySmall)
                val modeLabel = when (t.quickMode) {
                    TariffQuickMode.GENERAL -> " · botón General"
                    TariffQuickMode.TRUCK -> " · botón Camión"
                    TariffQuickMode.DAILY -> " · botón Ticket diario"
                    null -> ""
                }
                Text("Versión ${t.version}$modeLabel" + if (!t.active) " · desactivada" else "", style = MaterialTheme.typography.bodySmall)
            }
            if (onToggle != null) Switch(checked = t.active, onCheckedChange = onToggle)
        }
    }
}

/** Tarifas y métodos de pago los cambia el dueño en el panel web; aquí solo se ven. */
private const val FROM_PANEL = Cliente.CONFIG_DESDE_PANEL
private const val FROM_PANEL_NOTE =
    "Las tarifas y los métodos de pago los cambia el dueño en el panel web. Este teléfono los descarga solo " +
        "(para bajarlos ya: «Cuenta» → «Descargar configuración del servidor»)."

// ---------------------------------------------------------------- Edición

class TariffEditViewModel(
    private val repo: TariffRepository,
    private val tariffId: Long?,
    private val currency: CurrencySpec,
) : ViewModel() {
    var loaded by mutableStateOf(tariffId == null)
        private set
    var name by mutableStateOf("")
    var mode by mutableStateOf<TariffMode?>(null)
    var price by mutableStateOf("")
    var unitMinutes by mutableStateOf("")
    var fractionMinutes by mutableStateOf("")
    var graceMinutes by mutableStateOf("0")
    var graceMode by mutableStateOf(GraceMode.FREE_WITHIN_THEN_FULL)
    var maxAmount by mutableStateOf("")
    var maxPer24h by mutableStateOf(false)
    var roundingStep by mutableStateOf("1")
    var rounding by mutableStateOf(AmountRounding.UP)
    var initialAmount by mutableStateOf("")
    var minAmount by mutableStateOf("")
    /** Tramos como «20=500, 40=800, 60=1500» (hasta minutos = precio total); vacío = sin tramos. */
    var tiers by mutableStateOf("")
    /** null = para cualquier vehículo (se elige a mano al registrar). */
    var vehicleTypeId by mutableStateOf<Long?>(null)
    /** Botón del ingreso al que corresponde (General, Camión, Ticket diario); null = se elige a mano. */
    var quickMode by mutableStateOf<TariffQuickMode?>(null)
    var error by mutableStateOf<String?>(null)
    var saved by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var version by mutableStateOf(0)
        private set

    init {
        if (tariffId != null) viewModelScope.launch {
            repo.observe(tariffId).first()?.let { t ->
                name = t.name; mode = t.mode; price = currency.toInput(t.unitPriceMinor)
                unitMinutes = t.unitMinutes.toString(); fractionMinutes = t.fractionMinutes.toString()
                graceMinutes = t.graceMinutes.toString(); graceMode = t.graceMode
                maxAmount = t.maxAmountMinor?.let(currency::toInput).orEmpty(); maxPer24h = t.maxWindowMinutes == 1440
                roundingStep = currency.toInput(t.roundingStep); rounding = t.rounding; version = t.version
                initialAmount = if (t.initialAmountMinor > 0) currency.toInput(t.initialAmountMinor) else ""
                minAmount = t.minAmountMinor?.let(currency::toInput).orEmpty(); vehicleTypeId = t.vehicleTypeId
                quickMode = t.quickMode
                tiers = t.tiers.orEmpty()
            }
            loaded = true
        }
    }

    val isEdit get() = tariffId != null

    /** Construye los parámetros o devuelve el error a mostrar. Los importes se escriben en unidades de la moneda. */
    fun build(currency: CurrencySpec): Pair<TariffParams?, String?> {
        val m = mode ?: return null to "Elige la modalidad"
        val p = currency.parse(price) ?: return null to "Precio no válido"
        val unit = when (m) {
            TariffMode.PER_MINUTE -> 1
            TariffMode.PER_BLOCK -> unitMinutes.toIntOrNull() ?: return null to "Duración del bloque no válida"
            TariffMode.FLAT -> 0
        }
        val frac = when (m) {
            TariffMode.PER_MINUTE -> 1
            TariffMode.PER_BLOCK -> fractionMinutes.ifBlank { unitMinutes }.toIntOrNull() ?: return null to "Fracción no válida"
            TariffMode.FLAT -> 0
        }
        val grace = graceMinutes.ifBlank { "0" }.toIntOrNull() ?: return null to "Cortesía no válida"
        val max = if (maxAmount.isBlank()) null else currency.parse(maxAmount) ?: return null to "Máximo no válido"
        val step = if (roundingStep.isBlank()) 1L else currency.parse(roundingStep)?.minor ?: return null to "Redondeo no válido"
        val initial = if (initialAmount.isBlank()) Money.ZERO else currency.parse(initialAmount) ?: return null to "Cargo inicial no válido"
        val min = if (minAmount.isBlank()) null else currency.parse(minAmount) ?: return null to "Mínimo no válido"
        val tierList = if (m == TariffMode.PER_BLOCK) {
            TariffTier.parse(tiers) ?: return null to "Tramos no válidos: escríbelos como 20=500, 40=800, 60=1500"
        } else emptyList()
        val params = TariffParams(
            tariffId = tariffId ?: 0, version = version, name = name.trim(), mode = m, unitPrice = p,
            unitMinutes = unit, fractionMinutes = frac, graceMinutes = grace, graceMode = graceMode,
            maxAmount = max, maxWindowMinutes = if (max != null && maxPer24h) 1440 else null,
            roundingStep = if (step <= 0) 1 else step, rounding = rounding,
            initialAmount = if (m == TariffMode.FLAT) Money.ZERO else initial, minAmount = min, vehicleTypeId = vehicleTypeId,
            quickMode = quickMode, tiers = tierList,
        )
        return params.validationError()?.let { null to it } ?: (params to null)
    }

    fun save(currency: CurrencySpec) {
        if (saving) return
        val (params, problem) = build(currency)
        if (params == null) { error = problem; return }
        saving = true
        viewModelScope.launch {
            when (val r = repo.save(tariffId, params)) {
                is AppResult.Ok -> saved = true
                is AppResult.Err -> error = r.error.message
            }
            saving = false
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TariffEditScreen(tariffId: Long?, currency: CurrencySpec, onDone: () -> Unit) {
    val vm = appViewModel { TariffEditViewModel(it.tariffRepository, tariffId, currency) }
    val vehicleTypes by LocalAppContainer.current.vehicleTypeRepository.active.collectAsState(initial = emptyList())
    LaunchedEffect(vm.saved) { if (vm.saved) onDone() }
    var confirm by remember { mutableStateOf(false) }

    ScreenScaffold(title = if (vm.isEdit) "Editar tarifa" else "Nueva tarifa", onBack = onDone) {
        if (!vm.loaded) { Text("Cargando…"); return@ScreenScaffold }
        // Los importes se escriben en la moneda configurada, p. ej. "1200" o "12,50".
        val amountHint = "en ${currency.code}" + if (currency.decimals > 0) " (hasta ${currency.decimals} decimales)" else ""

        OutlinedTextField(vm.name, { vm.name = it.take(30) }, label = { Text("Nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text("Modalidad", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(TariffMode.PER_MINUTE to "Por minuto", TariffMode.PER_BLOCK to "Por bloques", TariffMode.FLAT to "Fija").forEach { (m, label) ->
                FilterChip(selected = vm.mode == m, onClick = { vm.mode = m }, label = { Text(label) })
            }
        }
        val mode = vm.mode
        if (mode != null) {
            NumberField(
                vm.price, { vm.price = it },
                when (mode) {
                    TariffMode.PER_MINUTE -> "Precio por minuto"
                    TariffMode.PER_BLOCK -> "Precio por bloque"
                    TariffMode.FLAT -> "Precio por estancia"
                },
                amountHint, decimal = currency.decimals > 0,
            )
            if (mode == TariffMode.PER_BLOCK) {
                NumberField(vm.unitMinutes, { vm.unitMinutes = it }, "Duración del bloque (minutos)", "p. ej. 60")
                NumberField(vm.fractionMinutes, { vm.fractionMinutes = it }, "Fracción de cobro (minutos)", "El bloque debe ser múltiplo de la fracción. Vacío = bloque completo")
                OutlinedTextField(
                    vm.tiers, { vm.tiers = it.take(200) },
                    label = { Text("Tramos (opcional)") },
                    supportingText = {
                        Text("Hasta minutos = precio total, separados por coma. Ej.: 20=500, 40=800, 60=1500. Pasado el último tramo se suma el precio por bloque. Vacío = sin tramos.")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            NumberField(vm.graceMinutes, { vm.graceMinutes = it }, "Cortesía (minutos)", "0 = sin cortesía")
            if ((vm.graceMinutes.toIntOrNull() ?: 0) > 0) {
                Text("Al superar la cortesía", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(vm.graceMode == GraceMode.FREE_WITHIN_THEN_FULL, { vm.graceMode = GraceMode.FREE_WITHIN_THEN_FULL }, label = { Text("Cobrar todo") })
                    FilterChip(vm.graceMode == GraceMode.ALWAYS_DEDUCTED, { vm.graceMode = GraceMode.ALWAYS_DEDUCTED }, label = { Text("Descontarla") })
                }
            }
            if (mode != TariffMode.FLAT) {
                NumberField(vm.initialAmount, { vm.initialAmount = it }, "Cargo inicial (opcional)", "Se suma una vez al superar la cortesía. $amountHint", decimal = currency.decimals > 0)
            }
            NumberField(vm.minAmount, { vm.minAmount = it }, "Importe mínimo (opcional)", "Tras la cortesía nunca se cobra menos. $amountHint", decimal = currency.decimals > 0)
            NumberField(vm.maxAmount, { vm.maxAmount = it }, "Importe máximo (opcional)", amountHint, decimal = currency.decimals > 0)
            if (vm.maxAmount.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!vm.maxPer24h, { vm.maxPer24h = false }, label = { Text("Por estancia") })
                    FilterChip(vm.maxPer24h, { vm.maxPer24h = true }, label = { Text("Cada 24 h") })
                }
            }
            NumberField(vm.roundingStep, { vm.roundingStep = it }, "Redondear el total a múltiplos de", "1 = sin redondeo. $amountHint", decimal = currency.decimals > 0)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(AmountRounding.UP to "Arriba", AmountRounding.HALF_UP to "Más cercano", AmountRounding.DOWN to "Abajo").forEach { (r, label) ->
                    FilterChip(vm.rounding == r, { vm.rounding = r }, label = { Text(label) })
                }
            }
            Text("Tipo de vehículo", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(vm.vehicleTypeId == null, { vm.vehicleTypeId = null }, label = { Text("Cualquiera (elección manual)") })
                vehicleTypes.forEach { vt -> FilterChip(vm.vehicleTypeId == vt.id, { vm.vehicleTypeId = vt.id }, label = { Text(vt.name) }) }
            }
            if (vm.vehicleTypeId != null) {
                Text(
                    "Se propondrá sola al registrar ese tipo de vehículo. No puede haber otra tarifa activa del mismo tipo con vigencia superpuesta.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("Botón del ingreso", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to "Ninguno (elección manual)", TariffQuickMode.GENERAL to "General", TariffQuickMode.TRUCK to "Camión", TariffQuickMode.DAILY to "Ticket diario")
                    .forEach { (q, label) -> FilterChip(vm.quickMode == q, { vm.quickMode = q }, label = { Text(label) }) }
            }
            if (vm.quickMode == TariffQuickMode.DAILY) {
                Text(
                    "Ticket diario: un bloque de 1440 minutos (24 h desde el ingreso), sin cortesía ni máximo. " +
                        "Pasadas las 24 h la app no calcula el cobro: esa regla aún no está definida.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Preview(vm, currency)
        }
        vm.error?.let { MessageCard(it, isError = true) }
        Button(
            onClick = { if (vm.isEdit) confirm = true else vm.save(currency) },
            enabled = !vm.saving,
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) { Text(if (vm.saving) "Guardando…" else "Guardar") }
    }

    if (confirm) {
        ConfirmDialog(
            title = "¿Guardar cambios?",
            text = "Se creará la versión ${vm.version + 1}. Solo se aplicará a ingresos registrados a partir de ahora; " +
                "las estancias activas y cerradas conservan la tarifa con la que entraron.",
            confirmLabel = "Guardar",
            onConfirm = { confirm = false; vm.save(currency) },
            onDismiss = { confirm = false },
        )
    }
}

@Composable
private fun Preview(vm: TariffEditViewModel, currency: CurrencySpec) {
    val (params, problem) = vm.build(currency)
    AppCard(contentPadding = 0.dp) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Vista previa del cobro", style = MaterialTheme.typography.titleSmall)
            if (params == null) {
                Text(problem ?: "", style = MaterialTheme.typography.bodySmall)
            } else {
                listOf(5L, 15L, 16L, 30L, 61L, 120L, 300L, 1500L).forEach { minutes ->
                    // Un ticket diario pasado de sus 24 h no tiene precio: la regla está pendiente.
                    val pending = params.quickMode == TariffQuickMode.DAILY && minutes > DailyTicket.COVERED_MINUTES
                    val amount = if (pending) "Regla pendiente" else currency.format(TariffCalculator.calculate(params, 0, minutes * 60_000).total)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(DurationFormat.minutes(minutes), style = MaterialTheme.typography.bodySmall)
                        Text(amount, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun NumberField(value: String, onChange: (String) -> Unit, label: String, hint: String, decimal: Boolean = false) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() || (decimal && (it == ',' || it == '.')) }.take(12)) },
        label = { Text(label) },
        supportingText = { Text(hint) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

// ---------------------------------------------------------------- Métodos de pago

@Composable
fun PaymentMethodsScreen(onBack: () -> Unit) {
    if (FROM_PANEL) {
        PaymentMethodsReadOnly(onBack)
        return
    }
    val repo: PaymentMethodRepository = com.estacionamiento.app.ui.LocalAppContainer.current.paymentMethodRepository
    val methods by repo.all.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var newKind by remember { mutableStateOf<PaymentMethodKind?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    ScreenScaffold(title = "Métodos de pago", onBack = onBack) {
        Text(
            "Escribe los métodos que aceptas e indica si son efectivo o electrónicos: solo lo cobrado en efectivo " +
                "entra al efectivo esperado del arqueo. No se borran: se desactivan.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(newName, { newName = it.take(24) }, label = { Text("Nuevo método") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        KindChips(newKind) { newKind = it }
        Button(onClick = {
            val kind = newKind ?: return@Button
            scope.launch {
                when (val r = repo.add(newName, kind)) {
                    is AppResult.Ok -> { newName = ""; newKind = null; error = null }
                    is AppResult.Err -> error = r.error.message
                }
            }
        }, enabled = newName.isNotBlank() && newKind != null, modifier = Modifier.fillMaxWidth()) { Text("Añadir") }
        error?.let { MessageCard(it, isError = true) }
        val list = methods
        if (list != null && list.isEmpty()) MessageCard("Sin métodos de pago no se pueden registrar cobros.")
        if (list != null && list.any { it.active && it.kind == PaymentMethodKind.UNSPECIFIED }) {
            MessageCard(
                "Hay métodos sin clasificar. Lo cobrado con ellos no se suma al efectivo esperado de la caja: indica si cada uno es efectivo o electrónico.",
                isError = true,
            )
        }
        list?.forEach { m ->
            AppCard(contentPadding = 0.dp) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(m.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(checked = m.active, onCheckedChange = { a -> scope.launch { repo.setActive(m.id, a) } })
                    }
                    KindChips(m.kind.takeIf { it != PaymentMethodKind.UNSPECIFIED }) { k ->
                        scope.launch {
                            when (val r = repo.setKind(m.id, k)) {
                                is AppResult.Ok -> error = null
                                is AppResult.Err -> error = r.error.message
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Métodos de pago que vienen del panel: solo se muestran. */
@Composable
private fun PaymentMethodsReadOnly(onBack: () -> Unit) {
    val methods by com.estacionamiento.app.ui.LocalAppContainer.current.paymentMethodRepository.all.collectAsState(initial = null)
    ScreenScaffold(title = "Métodos de pago", onBack = onBack) {
        MessageCard(FROM_PANEL_NOTE)
        methods?.forEach { m ->
            AppCard {
                Text(m.name, style = MaterialTheme.typography.titleMedium)
                val kind = when (m.kind) {
                    PaymentMethodKind.CASH -> "Efectivo"
                    PaymentMethodKind.ELECTRONIC -> "Electrónico"
                    PaymentMethodKind.UNSPECIFIED -> "Sin clasificar"
                }
                Text(kind + if (!m.active) " · desactivado" else "", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Efectivo o electrónico; sin selección = sin clasificar. */
@Composable
private fun KindChips(selected: PaymentMethodKind?, onSelect: (PaymentMethodKind) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected == PaymentMethodKind.CASH, { onSelect(PaymentMethodKind.CASH) }, label = { Text("Efectivo") })
        FilterChip(selected == PaymentMethodKind.ELECTRONIC, { onSelect(PaymentMethodKind.ELECTRONIC) }, label = { Text("Electrónico") })
        if (selected == null) Text("Sin clasificar", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
    }
}
