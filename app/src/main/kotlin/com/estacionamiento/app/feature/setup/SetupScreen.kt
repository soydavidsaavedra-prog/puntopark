package com.estacionamiento.app.feature.setup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.feature.menu.allowed
import com.estacionamiento.app.feature.printer.label
import com.estacionamiento.app.printer.LinkState
import com.estacionamiento.app.printer.PairedDevice
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.components.ChoiceOption
import com.estacionamiento.app.ui.components.ChoiceSelector
import com.estacionamiento.app.ui.components.MainActionButton
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.SetupStep
import com.estacionamiento.app.ui.components.SetupStepState
import com.estacionamiento.app.ui.navigation.Destination
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.core.AppResult
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import kotlinx.coroutines.launch

/** Impresora tal como la ve la guía: permiso, emparejados, la elegida y si está conectada de verdad. */
data class PrinterSetup(
    val bluetoothAvailable: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val hasPermission: Boolean = true,
    /** El operador negó «Dispositivos cercanos» en esta visita. */
    val permissionDenied: Boolean = false,
    val paired: List<PairedDevice> = emptyList(),
    val selectedAddress: String? = null,
    val link: LinkState = LinkState.Disconnected,
) {
    val connected: Boolean get() = link is LinkState.Connected
}

/** Estado de cada paso, ya resuelto: la pantalla solo lo dibuja. */
data class SetupState(
    val camera: SetupStepState,
    val printer: PrinterSetup,
    val server: ServerStatus,
    val tariffs: SetupStepState,
    val canTariffs: Boolean,
)

/** Acciones de la guía; cada una vuelve a la misma pantalla o abre la sección correspondiente. */
data class SetupActions(
    val onCamera: () -> Unit = {},
    val onRequestBluetooth: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onSelectPrinter: (PairedDevice) -> Unit = {},
    val onRefreshPrinters: () -> Unit = {},
    val onCheckServer: () -> Unit = {},
    val onNavigate: (Destination) -> Unit = {},
    val onFinish: () -> Unit = {},
)

/**
 * La guía se abre sola mientras no se haya terminado en este teléfono, para quien puede
 * configurar la impresora (hoy todos los roles, con el mismo permiso que la pantalla).
 */
object SetupGate {
    fun shouldOpen(operator: Operator?, settings: ParkingSettings): Boolean =
        operator != null && settings.setupPending && !settings.legacyCurrencyConflict &&
            AccessPolicy.allows(operator, Permission.CONFIGURE_PRINTER)
}

fun printerStepState(p: PrinterSetup): SetupStepState = if (p.connected) SetupStepState.DONE else SetupStepState.PENDING

fun serverStepState(s: ServerStatus): SetupStepState = if (s == ServerStatus.Reachable) SetupStepState.DONE else SetupStepState.PENDING

/**
 * Configuración inicial del teléfono: cámara, impresora, servidor y tarifas. Cada paso
 * se puede dejar para después; «Terminar» la marca hecha y ya no se abre sola.
 */
@Composable
fun SetupScreen(operator: Operator?, onNavigate: (Destination) -> Unit, onBack: () -> Unit) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cameraGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }
    var bluetoothTick by remember { mutableIntStateOf(0) }
    var bluetoothDenied by remember { mutableStateOf(false) }
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        bluetoothDenied = !granted
        bluetoothTick++
    }
    val hasBluetoothPermission = remember(bluetoothTick) { container.bluetooth.hasConnectPermission() }
    val paired = remember(bluetoothTick) { if (hasBluetoothPermission) container.bluetooth.pairedDevices() else emptyList() }
    val link by container.printerSession.state.collectAsStateWithLifecycle()
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val tariffs by container.tariffRepository.active.collectAsStateWithLifecycle(initialValue = null)
    var server by remember { mutableStateOf<ServerStatus>(ServerStatus.Checking) }
    var error by remember { mutableStateOf<String?>(null) }

    fun checkServer() {
        server = ServerStatus.Checking
        scope.launch { server = ServerCheck.run(container.accountConfig) }
    }
    LaunchedEffect(Unit) { checkServer() }

    val state = SetupState(
        camera = if (cameraGranted) SetupStepState.DONE else SetupStepState.PENDING,
        printer = PrinterSetup(
            bluetoothAvailable = container.bluetooth.isAvailable,
            bluetoothEnabled = container.bluetooth.isEnabled,
            hasPermission = hasBluetoothPermission,
            permissionDenied = bluetoothDenied && !hasBluetoothPermission,
            paired = paired,
            selectedAddress = settings?.printerAddress,
            link = link,
        ),
        server = server,
        tariffs = if (tariffs.isNullOrEmpty()) SetupStepState.PENDING else SetupStepState.DONE,
        canTariffs = allowed(operator, Destination.TARIFFS),
    )
    val actions = SetupActions(
        onCamera = { cameraLauncher.launch(Manifest.permission.CAMERA) },
        onRequestBluetooth = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        },
        onOpenAppSettings = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        },
        onSelectPrinter = { d ->
            scope.launch { (container.settingsRepository.setPrinterAddress(d.address, d.name) as? AppResult.Err)?.let { error = it.error.message } }
        },
        onRefreshPrinters = { bluetoothTick++ },
        onCheckServer = ::checkServer,
        onNavigate = onNavigate,
        onFinish = {
            scope.launch {
                when (val r = container.settingsRepository.markSetupDone()) {
                    is AppResult.Ok -> onBack()
                    is AppResult.Err -> error = r.error.message
                }
            }
        },
    )
    ScreenScaffold(title = "Configuración inicial", onBack = onBack) {
        error?.let { MessageCard(it, isError = true) }
        SetupContent(state, actions)
    }
}

@Composable
fun SetupContent(state: SetupState, actions: SetupActions) {
    Text(
        "Todo se guarda en el teléfono aunque no haya conexión. Puedes completar estos pasos ahora o más tarde.",
        style = MaterialTheme.typography.bodyMedium,
    )
    SetupStep(1, "Cámara", state.camera) {
        Text("Para leer la matrícula y el QR del ticket. Sin cámara se escribe a mano.", style = MaterialTheme.typography.bodySmall)
        if (state.camera != SetupStepState.DONE) StepButton("Permitir la cámara", actions.onCamera)
    }
    SetupStep(2, "Impresora MPT-II", printerStepState(state.printer)) { PrinterStep(state.printer, actions) }
    SetupStep(3, "Servidor", serverStepState(state.server)) {
        Text(serverText(state.server), style = MaterialTheme.typography.bodySmall)
        if (state.server != ServerStatus.NotConfigured) {
            StepButton(if (state.server == ServerStatus.Checking) "Comprobando…" else "Comprobar de nuevo", actions.onCheckServer)
        }
        StepButton("Abrir «Cuenta»") { actions.onNavigate(Destination.ACCOUNT) }
    }
    SetupStep(4, "Tarifas", state.tariffs) {
        Text(
            if (state.tariffs == SetupStepState.DONE) "Hay tarifas activas." else "Sin tarifas activas no se pueden registrar ingresos.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (state.canTariffs) StepButton("Abrir «Tarifas»") { actions.onNavigate(Destination.TARIFFS) }
        else if (state.tariffs != SetupStepState.DONE) Text("Pídele al dueño que las cree.", style = MaterialTheme.typography.bodySmall)
    }
    MainActionButton("Terminar configuración", actions.onFinish)
    Text(
        "Puedes terminar aunque falten pasos. La guía queda en Menú → Administración → Configuración inicial.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun PrinterStep(p: PrinterSetup, actions: SetupActions) {
    when {
        !p.bluetoothAvailable -> { Text("Este teléfono no tiene Bluetooth: no se puede usar la impresora.", style = MaterialTheme.typography.bodySmall); return }
        !p.bluetoothEnabled -> Text("El Bluetooth está apagado. Actívalo en los ajustes de Android y pulsa «Actualizar lista».", style = MaterialTheme.typography.bodySmall)
    }
    if (!p.hasPermission) {
        if (p.permissionDenied) {
            MessageCard(
                "Sin el permiso «Dispositivos cercanos» no se puede imprimir, pero el resto de la app funciona igual. " +
                    "Puedes darlo después aquí, en «Tickets e impresora» o en Ajustes de Android → Aplicaciones → esta app → Permisos.",
                isError = true,
            )
            StepButton("Abrir los ajustes de la app", actions.onOpenAppSettings)
        } else {
            Text("Para usar la impresora emparejada hace falta el permiso «Dispositivos cercanos».", style = MaterialTheme.typography.bodySmall)
        }
        StepButton("Permitir «Dispositivos cercanos»", actions.onRequestBluetooth)
        return
    }
    if (p.paired.isEmpty()) {
        Text("No hay equipos emparejados. Empareja la MPT-II en Ajustes → Bluetooth (PIN habitual 0000) y pulsa «Actualizar lista».", style = MaterialTheme.typography.bodySmall)
    } else {
        Text("Elige la impresora (★ = parece una MPT-II):", style = MaterialTheme.typography.bodySmall)
        ChoiceSelector(
            options = p.paired.map { ChoiceOption(it.address, (if (it.looksLikeMptii) "★ " else "") + it.name) },
            selected = p.selectedAddress,
            onSelect = { address -> p.paired.firstOrNull { it.address == address }?.let(actions.onSelectPrinter) },
            perRow = 1,
        )
    }
    TextButton(onClick = actions.onRefreshPrinters) { Text("Actualizar lista") }
    Text(printerText(p), style = MaterialTheme.typography.bodySmall)
    StepButton("Conectar y probar en «Tickets e impresora»") { actions.onNavigate(Destination.PRINTER) }
}

/** Lo que se sabe de verdad: elegir no es comprobar, y solo «conectada» viene de la conexión real. */
fun printerText(p: PrinterSetup): String = when {
    p.connected -> "Impresora: ${p.link.label()}. Imprime la página de prueba para confirmar el papel."
    p.selectedAddress == null -> "Aún no hay impresora elegida."
    else -> "Impresora elegida, todavía sin comprobar (${p.link.label().lowercase()}). Conéctala e imprime la página de prueba."
}

fun serverText(s: ServerStatus): String = when (s) {
    ServerStatus.NotConfigured -> "Configuración incompleta: esta versión no trae la dirección del servidor. La app funciona igual sin conexión."
    ServerStatus.Checking -> "Comprobando el servidor…"
    ServerStatus.Reachable -> "Servidor accesible."
    ServerStatus.Offline -> "Sin conexión con el servidor. Todo se guarda en el teléfono y se enviará cuando vuelva la red."
    is ServerStatus.Misconfigured -> "El servidor rechazó la configuración de esta versión (código ${s.code}). Avisa al dueño; la app funciona igual sin conexión."
    is ServerStatus.ServerError -> "El servidor respondió con un error (código ${s.code}). Prueba más tarde; la app funciona igual sin conexión."
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = Dimens.minTouch)) { Text(label) }
}
