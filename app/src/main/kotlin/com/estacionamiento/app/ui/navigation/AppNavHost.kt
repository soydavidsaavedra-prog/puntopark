package com.estacionamiento.app.ui.navigation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.currentBackStackEntryAsState
import com.estacionamiento.app.feature.menu.MenuScreen
import com.estacionamiento.app.feature.menu.allowed
import com.estacionamiento.app.ui.theme.AppIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.estacionamiento.app.camera.ScanMode
import com.estacionamiento.app.camera.ScannerScreen
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.feature.account.AccountScreen
import com.estacionamiento.app.feature.account.TeamScreen
import com.estacionamiento.app.feature.admin.AgreementEditScreen
import com.estacionamiento.app.feature.admin.AgreementsScreen
import com.estacionamiento.app.feature.admin.AuditScreen
import com.estacionamiento.app.feature.admin.BackupScreen
import com.estacionamiento.app.feature.admin.HistoryScreen
import com.estacionamiento.app.feature.admin.ReportsScreen
import com.estacionamiento.app.feature.admin.ShiftScreen
import com.estacionamiento.app.feature.admin.SpecialTicketIssueScreen
import com.estacionamiento.app.feature.admin.VehicleTypesScreen
import com.estacionamiento.app.feature.active.ActiveListScreen
import com.estacionamiento.app.feature.checkout.CheckoutSearchScreen
import com.estacionamiento.app.feature.checkout.StayDetailScreen
import com.estacionamiento.app.feature.dashboard.DashboardScreen
import com.estacionamiento.app.feature.entry.EntryScreen
import com.estacionamiento.app.feature.pending.PendingFeatureScreen
import com.estacionamiento.app.feature.printer.PrinterScreen
import com.estacionamiento.app.feature.settings.OperationSettingsScreen
import com.estacionamiento.app.feature.shift.CloseReportScreen
import com.estacionamiento.app.feature.setup.SetupGate
import com.estacionamiento.app.feature.setup.SetupScreen
import com.estacionamiento.app.feature.tariffs.PaymentMethodsScreen
import com.estacionamiento.app.feature.tariffs.TariffEditScreen
import com.estacionamiento.app.feature.tariffs.TariffListScreen
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission

/**
 * Destinos del panel. Los marcados con [phase] aún no están implementados.
 * [permission] es lo que exige [AccessPolicy] para abrirlo; null = cualquiera.
 */
enum class Destination(val route: String, val title: String, val phase: Int? = null, val permission: Permission? = null) {
    DASHBOARD("dashboard", "Panel"),
    SETTINGS("settings", "Ajustes de operación", permission = Permission.EDIT_CONFIG),
    ENTRY("entry", "Registrar ingreso", permission = Permission.REGISTER_ENTRY),
    ACTIVE("active", "Vehículos activos"),
    CHECKOUT("checkout", "Cobro y salida", permission = Permission.CHECKOUT),
    TARIFFS("tariffs", "Tarifas y métodos de pago", permission = Permission.EDIT_CONFIG),
    PRINTER("printer", "Tickets e impresora", permission = Permission.CONFIGURE_PRINTER),
    ACCOUNT("account", "Cuenta"),
    TEAM("team", "Equipo", permission = Permission.MANAGE_TEAM),
    SHIFT("shift", "Turno y caja", permission = Permission.OPERATE_SHIFT),
    HISTORY("history", "Historial", permission = Permission.VIEW_REPORTS),
    VEHICLE_TYPES("vehicle_types", "Tipos de vehículo", permission = Permission.EDIT_CONFIG),
    AGREEMENTS("agreements", "Convenios y tickets especiales", permission = Permission.ISSUE_SPECIAL_TICKET),
    REPORTS("reports", "Cierres y reportes", permission = Permission.OPERATE_SHIFT),
    BACKUP("backup", "Copia de seguridad", permission = Permission.CREATE_BACKUP),
    AUDIT("audit", "Registro de auditoría", permission = Permission.VIEW_REPORTS),
    PAYMENT_METHODS("payment_methods", "Métodos de pago", permission = Permission.EDIT_CONFIG),
    SETUP("setup", "Configuración inicial", permission = Permission.CONFIGURE_PRINTER),
    MENU("menu", "Menú"),
}

/** Pestañas de la barra inferior; cada una se muestra solo si el rol puede abrirla. */
private val TABS: List<Triple<Destination, String, ImageVector>> = listOf(
    Triple(Destination.DASHBOARD, "Inicio", Icons.Filled.Home),
    Triple(Destination.ACTIVE, "Vehículos", AppIcons.Car),
    Triple(Destination.SHIFT, "Caja", AppIcons.Cash),
    Triple(Destination.HISTORY, "Historial", Icons.AutoMirrored.Filled.List),
    Triple(Destination.MENU, "Menú", Icons.Filled.Menu),
)

private object Routes {
    const val TARIFF_EDIT = "tariff/{id}"
    const val AGREEMENT_EDIT = "agreement/{id}"
    const val TICKET_ISSUE = "special_ticket/new"
    fun agreement(id: Long?) = "agreement/${id ?: -1}"
    const val STAY = "stay/{id}"
    const val CLOSE_REPORT = "close_report/{id}"
    fun closeReport(id: Long) = "close_report/$id"
    const val SCAN_QR = "scan/qr"
    const val SCAN_PLATE = "scan/plate"
    /** Clave del resultado que el escáner deja en la pantalla anterior. */
    const val SCAN_RESULT = "scan_result"
    fun tariff(id: Long?) = "tariff/${id ?: -1}"
    fun stay(id: Long) = "stay/$id"
}

/**
 * Abre [content] solo si quien opera tiene [permission]; si no, explica por qué.
 * Mientras se lee el operador guardado no muestra nada.
 */
@Composable
private fun Guarded(operator: Operator?, permission: Permission?, onBack: () -> Unit, content: @Composable () -> Unit) {
    when {
        permission == null -> content()
        operator == null -> {}
        AccessPolicy.allows(operator, permission) -> content()
        else -> ScreenScaffold(title = "Sin permiso", onBack = onBack) {
            MessageCard(AccessPolicy.denial(operator, permission).orEmpty(), isError = true)
        }
    }
}

@Composable
fun AppNavHost(settings: ParkingSettings) {
    val nav = rememberNavController()
    val currency = settings.currency
    val back: () -> Unit = { nav.popBackStack() }
    val operator by LocalAppContainer.current.operatorRepository.operator.collectAsState(initial = null)
    val current by nav.currentBackStackEntryAsState()
    val tabs = TABS.filter { allowed(operator, it.first) }
    val onTab = current?.destination?.route in tabs.map { it.first.route }
    // Configuración inicial: se abre sola una vez por apertura de la app mientras no se termine.
    var setupOffered by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(operator, settings.setupPending) {
        if (!setupOffered && SetupGate.shouldOpen(operator, settings)) {
            setupOffered = true
            nav.navigate(Destination.SETUP.route) { launchSingleTop = true }
        }
    }
    Scaffold(
        // Solo en las pantallas principales; en formularios y detalles desaparece.
        bottomBar = {
            if (onTab) {
                NavigationBar {
                    tabs.forEach { (dest, label, icon) ->
                        NavigationBarItem(
                            selected = current?.destination?.hierarchy?.any { it.route == dest.route } == true,
                            onClick = {
                                nav.navigate(dest.route) {
                                    popUpTo(Destination.DASHBOARD.route) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(icon, contentDescription = null) },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        // Cada pantalla tiene su propio Scaffold: se descuenta la barra para no repetir el margen.
        NavHost(navController = nav, startDestination = Destination.DASHBOARD.route, modifier = Modifier.padding(padding).consumeWindowInsets(padding)) {
            composable(Destination.DASHBOARD.route) {
                DashboardScreen(settings = settings, onNavigate = { nav.navigate(it.route) })
            }
            composable(Destination.SETTINGS.route) {
                Guarded(operator, Destination.SETTINGS.permission, back) { OperationSettingsScreen(settings = settings, onBack = back) }
            }
            composable(Destination.ENTRY.route) { entry ->
                val scanned by entry.savedStateHandle.getStateFlow<String?>(Routes.SCAN_RESULT, null).collectAsState()
                Guarded(operator, Destination.ENTRY.permission, back) {
                    EntryScreen(
                        currency = currency,
                        onBack = back,
                        onOpenStay = { id -> nav.navigate(Routes.stay(id)) },
                        onScanPlate = { nav.navigate(Routes.SCAN_PLATE) },
                        scannedPlate = scanned,
                        onScannedPlateConsumed = { entry.savedStateHandle[Routes.SCAN_RESULT] = null },
                    )
                }
            }
            composable(Destination.ACTIVE.route) {
                ActiveListScreen(currency = currency, onOpen = { nav.navigate(Routes.stay(it)) }, onBack = back)
            }
            composable(Destination.CHECKOUT.route) { entry ->
                val scanned by entry.savedStateHandle.getStateFlow<String?>(Routes.SCAN_RESULT, null).collectAsState()
                Guarded(operator, Destination.CHECKOUT.permission, back) {
                    CheckoutSearchScreen(
                        currency = currency,
                        onOpenStay = { nav.navigate(Routes.stay(it)) },
                        onBack = back,
                        onScanQr = { nav.navigate(Routes.SCAN_QR) },
                        scannedCode = scanned,
                        onScannedCodeConsumed = { entry.savedStateHandle[Routes.SCAN_RESULT] = null },
                    )
                }
            }
            listOf(Routes.SCAN_QR to ScanMode.QR, Routes.SCAN_PLATE to ScanMode.PLATE).forEach { (route, mode) ->
                composable(route) {
                    ScannerScreen(
                        mode = mode,
                        onResult = { value ->
                            nav.previousBackStackEntry?.savedStateHandle?.set(Routes.SCAN_RESULT, value)
                            nav.popBackStack()
                        },
                        onCancel = back,
                    )
                }
            }
            composable(Destination.TARIFFS.route) {
                Guarded(operator, Destination.TARIFFS.permission, back) {
                    TariffListScreen(
                        currency = currency,
                        onEdit = { nav.navigate(Routes.tariff(it)) },
                        onPaymentMethods = { nav.navigate(Destination.PAYMENT_METHODS.route) },
                        onBack = back,
                    )
                }
            }
            composable(Routes.TARIFF_EDIT, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                val id = entry.arguments?.getLong("id")?.takeIf { it > 0 }
                Guarded(operator, Permission.EDIT_CONFIG, back) { TariffEditScreen(tariffId = id, currency = currency, onDone = back) }
            }
            composable(Destination.PAYMENT_METHODS.route) {
                Guarded(operator, Destination.PAYMENT_METHODS.permission, back) { PaymentMethodsScreen(onBack = back) }
            }
            composable(Destination.MENU.route) { MenuScreen(operator = operator, onNavigate = { nav.navigate(it.route) }) }
            composable(Destination.PRINTER.route) {
                Guarded(operator, Destination.PRINTER.permission, back) { PrinterScreen(settings = settings, onBack = back) }
            }
            composable(Destination.ACCOUNT.route) { AccountScreen(onBack = back) }
            composable(Destination.SETUP.route) {
                Guarded(operator, Destination.SETUP.permission, back) { SetupScreen(operator = operator, onNavigate = { nav.navigate(it.route) }, onBack = back) }
            }
            composable(Destination.TEAM.route) { Guarded(operator, Destination.TEAM.permission, back) { TeamScreen(onBack = back) } }
            composable(Routes.STAY, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                StayDetailScreen(stayId = entry.arguments?.getLong("id") ?: 0, settings = settings, onBack = back)
            }
            composable(Destination.SHIFT.route) {
                Guarded(operator, Destination.SHIFT.permission, back) {
                    ShiftScreen(currency = currency, onOpenClose = { nav.navigate(Routes.closeReport(it)) }, onBack = back)
                }
            }
            composable(Destination.HISTORY.route) {
                Guarded(operator, Destination.HISTORY.permission, back) {
                    HistoryScreen(currency = currency, onOpenStay = { nav.navigate(Routes.stay(it)) }, onBack = back)
                }
            }
            composable(Destination.VEHICLE_TYPES.route) { Guarded(operator, Destination.VEHICLE_TYPES.permission, back) { VehicleTypesScreen(onBack = back) } }
            composable(Destination.AGREEMENTS.route) {
                Guarded(operator, Destination.AGREEMENTS.permission, back) {
                    AgreementsScreen(
                        currency = currency,
                        onEditAgreement = { nav.navigate(Routes.agreement(it)) },
                        onIssueTicket = { nav.navigate(Routes.TICKET_ISSUE) },
                        onBack = back,
                    )
                }
            }
            composable(Routes.AGREEMENT_EDIT, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                Guarded(operator, Permission.EDIT_CONFIG, back) {
                    AgreementEditScreen(agreementId = entry.arguments?.getLong("id")?.takeIf { it > 0 }, currency = currency, onDone = back)
                }
            }
            composable(Routes.TICKET_ISSUE) {
                Guarded(operator, Permission.ISSUE_SPECIAL_TICKET, back) { SpecialTicketIssueScreen(currency = currency, onDone = back) }
            }
            composable(Destination.REPORTS.route) {
                Guarded(operator, Destination.REPORTS.permission, back) {
                    ReportsScreen(currency = currency, onOpenClose = { nav.navigate(Routes.closeReport(it)) }, onBack = back)
                }
            }
            composable(Routes.CLOSE_REPORT, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                // El permiso de cada cierre lo revisa el repositorio (propio o todos, según el rol).
                Guarded(operator, Permission.OPERATE_SHIFT, back) { CloseReportScreen(shiftId = entry.arguments?.getLong("id") ?: 0, onBack = back) }
            }
            composable(Destination.BACKUP.route) {
                Guarded(operator, Destination.BACKUP.permission, back) {
                    BackupScreen(canRestore = operator?.let { AccessPolicy.allows(it, Permission.RESTORE_BACKUP) } == true, onBack = back)
                }
            }
            composable(Destination.AUDIT.route) { Guarded(operator, Destination.AUDIT.permission, back) { AuditScreen(onBack = back) } }
            Destination.entries.filter { it.phase != null }.forEach { dest ->
                composable(dest.route) {
                    PendingFeatureScreen(title = dest.title, phase = dest.phase!!, onBack = back)
                }
            }
        }
    }
}
