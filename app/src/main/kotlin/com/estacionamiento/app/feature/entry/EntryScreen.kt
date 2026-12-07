package com.estacionamiento.app.feature.entry

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.estacionamiento.app.data.repository.toParams
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.PlateDisplay
import com.estacionamiento.app.ui.components.PrimaryActionButton
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.tariff.ChargeBreakdown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.heightIn
import com.estacionamiento.app.ui.components.ChoiceOption
import com.estacionamiento.app.ui.components.ChoiceSelector
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Permission
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.repository.VehicleTypeRepository
import com.estacionamiento.app.data.repository.AgreementRepository
import com.estacionamiento.app.data.db.AgreementEntity
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.pricing.EntryModeRules
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.pricing.EntrySelection
import com.estacionamiento.domain.pricing.ExclusiveOption
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.app.data.db.VehicleTypeEntity
import com.estacionamiento.app.ui.components.rememberNow
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.TariffRules
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.QrCode
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.app.feature.printer.StayPrintSection
import com.estacionamiento.app.printer.PrintService
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.plate.Plate
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class EntryViewModel(
    private val stays: StayRepository,
    tariffs: TariffRepository,
    vehicleTypes: VehicleTypeRepository,
    agreements: AgreementRepository,
    private val printService: PrintService,
) : ViewModel() {
    val activeTariffs: StateFlow<List<TariffEntity>?> = tariffs.active.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val activeVehicleTypes: StateFlow<List<VehicleTypeEntity>> = vehicleTypes.active.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val activeAgreements: StateFlow<List<AgreementEntity>> = agreements.active.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Tipo de vehículo elegido; null = sin especificar (solo tarifas para cualquier vehículo). */
    var vehicleTypeId by mutableStateOf<Long?>(null)
        private set

    /** Atajo de tarifa elegido: normal (por defecto), camión o cliente exclusivo. Vale solo el último. */
    var mode by mutableStateOf(EntryMode.NORMAL)
        private set
    /** Convenio de cliente exclusivo; solo en [EntryMode.EXCLUSIVE]. */
    var agreementId by mutableStateOf<Long?>(null)
        private set
    /** Motivo por el que la modalidad elegida no se puede usar; bloquea el registro. */
    var modeError by mutableStateOf<String?>(null)
        private set
    /** Convenios entre los que el operador debe elegir (nunca se elige uno por él). */
    var exclusiveChoices by mutableStateOf<List<ExclusiveOption>>(emptyList())
        private set
    /** true cuando el operador ya tocó la tarifa o la modalidad: la carga de datos no la cambia. */
    private var touched = false

    /** Tarifas que el operador puede elegir a mano en la modalidad actual. */
    fun usableTariffs(all: List<TariffEntity>, now: Long): List<TariffEntity> {
        val candidates = all.map { it.candidate() }
        val ids = when (mode) {
            EntryMode.EXCLUSIVE -> setOfNotNull(tariffId)
            EntryMode.NORMAL -> if (vehicleTypeId == null) {
                EntryModeRules.normalTariffs(candidates, activeAgreements.value.map { it.option() }, now).map { it.id }.toSet()
            } else TariffRules.usable(candidates, vehicleTypeId, now).filter { it.quickMode != TariffQuickMode.DAILY }.map { it.id }.toSet()
            EntryMode.TRUCK -> TariffRules.usable(candidates, vehicleTypeId, now).filter { it.vehicleTypeId == vehicleTypeId }.map { it.id }.toSet()
            EntryMode.DAILY -> setOfNotNull(tariffId)
        }
        return all.filter { it.id in ids }
    }

    /** Cambia el tipo a mano y propone la tarifa de ese tipo si hay exactamente una vigente. */
    fun selectVehicleType(id: Long?, all: List<TariffEntity>, now: Long) {
        val truck = truckTypeId()
        if (id != null && id == truck) { selectMode(EntryMode.TRUCK, all, now); return }
        touched = true
        mode = EntryMode.NORMAL; agreementId = null; modeError = null; exclusiveChoices = emptyList()
        vehicleTypeId = id
        if (id == null) { resolveMode(EntryMode.NORMAL, all, now); return }
        val suggested = TariffRules.suggested(all.map { it.candidate() }, id, now)
        if (suggested != null) tariffId = suggested.id
        else if (usableTariffs(all, now).none { it.id == tariffId }) tariffId = null
    }

    /** Atajos de la pantalla. Reemplaza por completo la selección anterior. */
    fun selectMode(newMode: EntryMode, all: List<TariffEntity>, now: Long, chosenAgreementId: Long? = null) {
        touched = true
        resolveMode(newMode, all, now, chosenAgreementId)
    }

    fun chooseTariff(id: Long) { touched = true; tariffId = id }

    private fun resolveMode(newMode: EntryMode, all: List<TariffEntity>, now: Long, chosenAgreementId: Long? = null) {
        mode = newMode
        error = null
        val selection = EntryModeRules.resolve(
            newMode, all.map { it.candidate() }, truckTypeId(), activeAgreements.value.map { it.option() }, now, chosenAgreementId,
        )
        when (selection) {
            is EntrySelection.Ready -> {
                vehicleTypeId = selection.vehicleTypeId; tariffId = selection.tariffId; agreementId = selection.agreementId
                modeError = null; exclusiveChoices = if (newMode == EntryMode.EXCLUSIVE) exclusiveChoices.takeIf { chosenAgreementId != null }.orEmpty() else emptyList()
            }
            is EntrySelection.NeedsChoice -> {
                vehicleTypeId = null; tariffId = null; agreementId = null; modeError = null; exclusiveChoices = selection.options
            }
            is EntrySelection.Unavailable -> {
                vehicleTypeId = if (newMode == EntryMode.TRUCK) truckTypeId() else null
                tariffId = null; agreementId = null; modeError = selection.reason; exclusiveChoices = emptyList()
            }
        }
    }

    /** Deja la tarifa normal mientras cargan tarifas, tipos y convenios, hasta que el operador elija otra cosa. */
    fun applyDefault(all: List<TariffEntity>, now: Long) {
        if (!touched) resolveMode(EntryMode.NORMAL, all, now)
    }

    /** El tipo «Camión» de la configuración local (sin tildes ni mayúsculas). */
    private fun truckTypeId(): Long? = activeVehicleTypes.value.firstOrNull {
        java.text.Normalizer.normalize(it.name, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").trim().equals("camion", ignoreCase = true)
    }?.id

    private fun TariffEntity.candidate() = TariffCandidate(id, name, vehicleTypeId, Validity(validFrom, validTo), active, quickMode)

    private fun AgreementEntity.option() =
        ExclusiveOption(id, name, kind, active, Validity(validFrom, validTo), vehicleTypeId, agreedTariffId)

    var plate by mutableStateOf("")
    var tariffId by mutableStateOf<Long?>(null)
    var confirming by mutableStateOf(false)
    var duplicates by mutableStateOf<List<StayEntity>?>(null)
        private set
    var duplicateReason by mutableStateOf("")
    var created by mutableStateOf<StayEntity?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    val normalizedPlate get() = Plate.normalize(plate)

    /** Una petición por ingreso: si se repite (reintento), no se crea otra estancia. */
    private var requestId = Uuids.random()

    fun requestConfirm() {
        error = Plate.validate(normalizedPlate)
            ?: modeError
            ?: if (mode == EntryMode.EXCLUSIVE && agreementId == null) "Elige el convenio del cliente exclusivo" else null
            ?: if (tariffId == null) "Elige una tarifa" else null
        if (error == null) confirming = true
    }

    /** [reason] solo se envía tras el aviso de matrícula ya activa. */
    fun register(reason: String? = null) {
        val tid = tariffId ?: return
        if (busy || created != null) return // evita doble registro por doble toque
        busy = true
        confirming = false
        viewModelScope.launch {
            when (val r = stays.registerEntry(plate, tid, reason, requestId, vehicleTypeId, agreementId, mode)) {
                is AppResult.Ok -> when (val o = r.value) {
                    is EntryOutcome.Created -> {
                        created = o.stay; duplicates = null
                        // El registro ya está guardado: la impresión es un paso aparte que puede fallar.
                        launch { printService.print(o.printJobId) }
                    }
                    is EntryOutcome.DuplicatePlate -> duplicates = o.existing
                }
                is AppResult.Err -> error = r.error.message
            }
            busy = false
        }
    }

    fun dismissDuplicate() { duplicates = null; duplicateReason = "" }

    fun reset() {
        plate = ""; created = null; duplicates = null; duplicateReason = ""; error = null; vehicleTypeId = null
        mode = EntryMode.NORMAL; agreementId = null; modeError = null; exclusiveChoices = emptyList(); tariffId = null
        touched = false
        activeTariffs.value?.let { resolveMode(EntryMode.NORMAL, it, System.currentTimeMillis()) }
        requestId = Uuids.random()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EntryScreen(currency: CurrencySpec, onBack: () -> Unit, onOpenStay: (Long) -> Unit, onScanPlate: (() -> Unit)?, scannedPlate: String?, onScannedPlateConsumed: () -> Unit) {
    val vm = appViewModel { EntryViewModel(it.stayRepository, it.tariffRepository, it.vehicleTypeRepository, it.agreementRepository, it.printService) }
    val agreements by vm.activeAgreements.collectAsStateWithLifecycle()
    val allTariffs by vm.activeTariffs.collectAsStateWithLifecycle()
    val vehicleTypes by vm.activeVehicleTypes.collectAsStateWithLifecycle()
    val operator by com.estacionamiento.app.ui.LocalAppContainer.current.operatorRepository.operator.collectAsStateWithLifecycle(initialValue = null)
    // La excepción de matrícula duplicada la registra la supervisora o el dueño (P21).
    val mayAuthorizeDuplicate = operator?.let { AccessPolicy.allows(it, Permission.AUTHORIZE_DUPLICATE_PLATE) } == true
    val now = rememberNow(60_000)
    val tariffs = allTariffs?.let { vm.usableTariffs(it, now) }
    // Solo presentación: marca que la matrícula vino de la cámara hasta que el operador la edite.
    var fromCamera by rememberSaveable { mutableStateOf(false) }
    var moreOpen by rememberSaveable { mutableStateOf(false) }
    // Tarifa normal por defecto, una vez cargadas las tarifas y los convenios locales.
    LaunchedEffect(allTariffs, vehicleTypes, agreements) { allTariffs?.let { vm.applyDefault(it, now) } }
    LaunchedEffect(scannedPlate) {
        if (scannedPlate != null) { vm.plate = scannedPlate; fromCamera = true; onScannedPlateConsumed() }
    }

    val created = vm.created
    ScreenScaffold(title = if (created == null) "Registrar ingreso" else "Ingreso registrado", onBack = onBack) {
        if (created != null) {
            CreatedTicket(created, onNew = { vm.reset(); fromCamera = false; moreOpen = false }, onOpen = { onOpenStay(created.id) }, onBack = onBack)
            return@ScreenScaffold
        }
        val list = tariffs
        if (allTariffs?.isEmpty() == true) {
            MessageCard("No hay tarifas activas. Crea una en «Tarifas» antes de registrar ingresos.", isError = true)
            return@ScreenScaffold
        }
        // 1. Captura: cámara o teclado.
        if (onScanPlate != null) {
            PrimaryActionButton(
                "Leer matrícula con la cámara", AppIcons.Camera, onScanPlate,
                height = Dimens.actionHeight, secondary = true,
            )
        }
        // 2. Matrícula: el dato más destacado de la pantalla.
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                Text("Matrícula", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (fromCamera && vm.plate.isNotEmpty()) StatusChip(StatusKind.PENDING, "Leída por cámara: confírmala")
            }
            OutlinedTextField(
                value = vm.plate,
                onValueChange = { vm.plate = it.uppercase().take(14); fromCamera = false },
                placeholder = { Text("ABCD12") },
                supportingText = { Text("Se guarda como: ${vm.normalizedPlate.ifEmpty { "—" }}") },
                isError = vm.error != null && Plate.validate(vm.normalizedPlate) != null,
                singleLine = true,
                textStyle = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, letterSpacing = 2.sp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // 3. Modalidad del día a día y resumen de lo que se cobrará.
        val selectedTariff = allTariffs?.firstOrNull { it.id == vm.tariffId }
        val summary = selectedTariff?.let { t ->
            val agreement = agreements.firstOrNull { it.id == vm.agreementId }?.let { "Convenio ${it.name} · " }.orEmpty()
            "$agreement${t.name} (versión ${t.version}): ${ChargeBreakdown.describeTariff(t.toParams(), currency)}"
        }
        // Se abre sola cuando falta elegir algo que solo está ahí.
        val mustOpen = vm.mode == EntryMode.EXCLUSIVE || vm.exclusiveChoices.isNotEmpty() ||
            (vm.tariffId == null && vm.modeError == null && !list.isNullOrEmpty())
        EntryModeSection(
            mode = vm.mode,
            onMode = { vm.selectMode(it, allTariffs.orEmpty(), now) },
            summary = summary,
            modeError = vm.modeError,
            moreOpen = moreOpen || mustOpen,
            onToggleMore = if (mustOpen) null else ({ moreOpen = !moreOpen }),
        )
        // 4. Más opciones de tarifa: tipo de vehículo, cliente exclusivo y tarifa a mano.
        if (moreOpen || mustOpen) {
            if (vehicleTypes.isNotEmpty()) {
                SectionTitle("Tipo de vehículo")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                    FilterChip(vm.vehicleTypeId == null, { vm.selectVehicleType(null, allTariffs.orEmpty(), now) }, label = { Text("Sin especificar") })
                    vehicleTypes.forEach { vt ->
                        FilterChip(vm.vehicleTypeId == vt.id, { vm.selectVehicleType(vt.id, allTariffs.orEmpty(), now) }, label = { Text(vt.name) })
                    }
                }
            }
            SectionTitle("Cliente exclusivo")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                FilterChip(
                    vm.mode == EntryMode.EXCLUSIVE,
                    { vm.selectMode(if (vm.mode == EntryMode.EXCLUSIVE) EntryMode.NORMAL else EntryMode.EXCLUSIVE, allTariffs.orEmpty(), now) },
                    label = { Text(if (vm.mode == EntryMode.EXCLUSIVE) "✓ Cliente exclusivo" else "Cliente exclusivo") },
                )
                vm.exclusiveChoices.forEach { o ->
                    FilterChip(vm.agreementId == o.agreementId, { vm.selectMode(EntryMode.EXCLUSIVE, allTariffs.orEmpty(), now, o.agreementId) }, label = { Text(o.name) })
                }
            }
            // En «Cliente exclusivo» la tarifa la fija el convenio.
            if (vm.mode != EntryMode.EXCLUSIVE && !list.isNullOrEmpty()) {
                SectionTitle("Tarifa")
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
                    list.forEach { t ->
                        val selected = vm.tariffId == t.id
                        AppCard(
                            onClick = { vm.chooseTariff(t.id) },
                            contentPadding = 14.dp,
                            modifier = if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium) else Modifier,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = selected, onClick = { vm.chooseTariff(t.id) })
                                Column(Modifier.weight(1f)) {
                                    Text(t.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        ChargeBreakdown.describeTariff(t.toParams(), currency),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        vm.error?.let { MessageCard(it, isError = true) }
        // 5. Confirmación.
        PrimaryActionButton(
            if (vm.busy) "Registrando…" else "Registrar ingreso",
            AppIcons.EntryArrow,
            vm::requestConfirm,
            enabled = !vm.busy && vm.modeError == null,
        )
    }

    if (vm.confirming) {
        val tariffName = allTariffs?.firstOrNull { it.id == vm.tariffId }?.let { "${it.name} (v${it.version})" }.orEmpty()
        ConfirmDialog(
            title = "Confirmar ingreso",
            text = "Matrícula ${vm.normalizedPlate}\n" +
                (vehicleTypes.firstOrNull { it.id == vm.vehicleTypeId }?.let { "Vehículo: ${it.name}\n" } ?: "") +
                (agreements.firstOrNull { it.id == vm.agreementId }?.let { "Convenio: ${it.name}\n" } ?: "") +
                "Tarifa: $tariffName\nLa hora de entrada será la actual.",
            confirmLabel = "Registrar",
            onConfirm = { vm.register() },
            onDismiss = { vm.confirming = false },
        )
    }
    vm.duplicates?.let { existing ->
        ConfirmDialog(
            title = "Matrícula ya dentro",
            text = "${vm.normalizedPlate} ya tiene ${existing.size} estancia(s) activa(s): " +
                existing.joinToString { "${PublicCode.display(it.publicCode)} (entrada ${formatDateTime(it.entryAt)})" } +
                if (mayAuthorizeDuplicate) ".\nSi es un caso legítimo, indica el motivo: quedará registrado y se revisará."
                else ".\nNo se registra dos veces. Si es un caso legítimo, la supervisora o el dueño lo registra con su sesión y el motivo.",
            confirmLabel = "Registrar igualmente",
            confirmEnabled = mayAuthorizeDuplicate && vm.duplicateReason.trim().length >= 3,
            onConfirm = { vm.register(vm.duplicateReason) },
            onDismiss = vm::dismissDuplicate,
            extraContent = if (mayAuthorizeDuplicate) {
                { OutlinedTextField(vm.duplicateReason, { vm.duplicateReason = it.take(120) }, label = { Text("Motivo") }, modifier = Modifier.fillMaxWidth()) }
            } else {
                null
            },
        )
    }
}

@Composable
private fun CreatedTicket(stay: StayEntity, onNew: () -> Unit, onOpen: () -> Unit, onBack: () -> Unit) {
    Banner("Ingreso registrado. Entrega el ticket al cliente.", BannerKind.SUCCESS)
    AppCard {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Dimens.gapSmall)) {
            PlateDisplay(stay.plate)
            StatusChip(StatusKind.INSIDE)
            Text(PublicCode.display(stay.publicCode), style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
            QrCode(QrPayload.forStay(stay.publicCode), Modifier.widthIn(max = 240.dp).fillMaxWidth())
        }
        LabeledValue("Entrada", formatDateTime(stay.entryAt))
    }
    StayPrintSection(stay.id, closed = false)
    PrimaryActionButton("Registrar otro ingreso", AppIcons.EntryArrow, onNew, height = Dimens.actionHeight)
    OutlinedButton(onClick = onOpen, modifier = Modifier.fillMaxWidth().height(Dimens.fieldMinHeight)) { Text("Ver estancia") }
    OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(Dimens.fieldMinHeight)) { Text("Volver al panel") }
}

/**
 * Modalidades del día a día. «Cliente exclusivo» está en «Más opciones de tarifa».
 * Camión y Ticket diario solo aparecen si el cliente los usa (`cliente/cliente.json`).
 */
internal val ALL_QUICK_MODES = listOf(
    ChoiceOption(EntryMode.NORMAL, "General", AppIcons.Car),
    ChoiceOption(EntryMode.TRUCK, "Camión", AppIcons.Truck),
    ChoiceOption(EntryMode.DAILY, "Ticket diario", AppIcons.Calendar),
)
internal val QUICK_MODES = ALL_QUICK_MODES.filter {
    when (it.value) {
        EntryMode.TRUCK -> Cliente.USA_CAMION
        EntryMode.DAILY -> Cliente.USA_DIARIO
        else -> true
    }
}

/**
 * Selector de modalidad, una línea con lo que se cobrará y el acceso a más opciones.
 * [onToggleMore] es null cuando las opciones deben quedar abiertas (falta elegir algo ahí).
 */
@Composable
internal fun EntryModeSection(
    mode: EntryMode,
    onMode: (EntryMode) -> Unit,
    summary: String?,
    modeError: String?,
    moreOpen: Boolean,
    onToggleMore: (() -> Unit)?,
    options: List<ChoiceOption<EntryMode>> = QUICK_MODES,
) {
    SectionTitle("Modalidad")
    ChoiceSelector(options, selected = mode.takeIf { it != EntryMode.EXCLUSIVE }, onSelect = onMode)
    when {
        modeError != null -> MessageCard("No disponible: $modeError", isError = true)
        summary != null -> Text(
            "Se aplicará: $summary",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth(),
        )
        else -> Text("Falta elegir la tarifa o el convenio.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
    if (onToggleMore != null) {
        TextButton(onClick = onToggleMore, modifier = Modifier.heightIn(min = Dimens.minTouch)) {
            Text(if (moreOpen) "Ocultar opciones de tarifa" else "Más opciones de tarifa")
        }
    }
}
