package com.estacionamiento.app.feature.menu

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.estacionamiento.app.ui.components.MenuItem
import com.estacionamiento.app.ui.components.MenuSection
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.navigation.Destination
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Operator

/** Una entrada del menú: el destino, su texto en el menú y su icono. */
data class MenuEntry(val destination: Destination, val label: String, val icon: ImageVector)

/**
 * Todas las pantallas de la app, por secciones. No se quitó ninguna: la barra
 * inferior y el inicio llevan a las más usadas y el resto queda aquí.
 */
val MENU_SECTIONS: List<Pair<String, List<MenuEntry>>> = listOf(
    "Operación" to listOf(
        MenuEntry(Destination.CHECKOUT, "Buscar ticket y cobrar", Icons.Filled.Search),
        MenuEntry(Destination.ACTIVE, "Vehículos activos", AppIcons.Car),
        MenuEntry(Destination.ENTRY, "Registrar ingreso", AppIcons.EntryArrow),
        MenuEntry(Destination.SHIFT, "Turno y caja", Icons.Filled.DateRange),
        MenuEntry(Destination.AGREEMENTS, "Convenios y tickets especiales", AppIcons.Ticket),
    ),
    "Consulta" to listOf(
        MenuEntry(Destination.HISTORY, "Historial", Icons.AutoMirrored.Filled.List),
        MenuEntry(Destination.REPORTS, "Cierres y reportes", AppIcons.Chart),
        MenuEntry(Destination.AUDIT, "Registro de auditoría", Icons.Filled.Info),
    ),
    "Administración" to listOf(
        MenuEntry(Destination.SETUP, "Configuración inicial", Icons.Filled.Settings),
        MenuEntry(Destination.TARIFFS, "Tarifas", AppIcons.Cash),
        MenuEntry(Destination.PAYMENT_METHODS, "Métodos de pago", AppIcons.Cash),
        MenuEntry(Destination.VEHICLE_TYPES, "Tipos de vehículo", AppIcons.Car),
        MenuEntry(Destination.TEAM, "Equipo", Icons.Filled.Person),
        MenuEntry(Destination.PRINTER, "Tickets e impresora", AppIcons.Printer),
        MenuEntry(Destination.SETTINGS, "Ajustes de operación", Icons.Filled.Settings),
        MenuEntry(Destination.BACKUP, "Copia de seguridad", AppIcons.Backup),
        MenuEntry(Destination.ACCOUNT, "Cuenta y PIN", Icons.Filled.Person),
    ),
)

/** Secciones con solo lo que [operator] puede abrir; las secciones vacías no se muestran. */
fun visibleMenu(operator: Operator?): List<Pair<String, List<MenuEntry>>> =
    MENU_SECTIONS.map { (title, entries) -> title to entries.filter { allowed(operator, it.destination) } }.filter { it.second.isNotEmpty() }

fun allowed(operator: Operator?, d: Destination): Boolean =
    d.permission == null || (operator != null && AccessPolicy.allows(operator, d.permission))

@Composable
fun MenuScreen(operator: Operator?, onNavigate: (Destination) -> Unit) {
    ScreenScaffold(title = "Menú", onBack = null) {
        visibleMenu(operator).forEach { (title, entries) ->
            MenuSection(title) {
                entries.forEach { e -> MenuItem(e.label, e.icon, { onNavigate(e.destination) }, note = e.destination.phase?.let { "Disponible en la fase $it" }) }
            }
        }
    }
}
