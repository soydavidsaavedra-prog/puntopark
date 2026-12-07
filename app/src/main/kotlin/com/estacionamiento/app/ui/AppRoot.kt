package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.AppContainer
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.feature.access.AccessScreen
import com.estacionamiento.app.feature.access.ForcedPinChangeScreen
import com.estacionamiento.app.feature.account.AccountScreen
import com.estacionamiento.app.feature.shift.CloseReportScreen
import com.estacionamiento.app.feature.shift.CloseShiftScreen
import com.estacionamiento.app.feature.shift.ForeignShiftScreen
import com.estacionamiento.app.feature.shift.OpeningScreen
import com.estacionamiento.app.feature.shift.ShiftSession
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.navigation.AppNavHost
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Lo que decide qué pantalla ve el teléfono al abrir la app. */
data class RootState(
    val settings: ParkingSettings,
    val operator: Operator,
    val open: ShiftEntity?,
    val closed: List<ShiftEntity>,
)

class RootViewModel(c: AppContainer) : ViewModel() {
    /** null mientras se lee la base de datos por primera vez. */
    val state: StateFlow<RootState?> = combine(
        c.settingsRepository.settings, c.operatorRepository.operator, c.shiftRepository.open, c.shiftRepository.closed,
    ) { s, op, open, closed -> RootState(s, op, open, closed) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val session: ShiftSession = c.shiftSession
    val quickAccess = c.quickAccess
    val unlocked: StateFlow<String?> = quickAccess?.unlocked ?: MutableStateFlow(null)
    val pinChangeRequired: StateFlow<Boolean> = quickAccess?.pinChangeRequired ?: MutableStateFlow(false)

    /** Cierre de caja terminado: el reporte ya se vio y se vuelve a la selección de perfil. */
    fun finishCloseAndLock() {
        session.finishReview()
        viewModelScope.launch { quickAccess?.lock("cierre_de_caja") }
    }
}

/**
 * Raíz de la app. Flujo obligatorio, sin configuración inicial:
 * identificarse → abrir caja → operar → cerrar caja → reporte de cierre.
 * Los repositorios aplican las mismas reglas (esto solo elige la pantalla).
 */
@Composable
fun AppRoot() {
    val vm = appViewModel { RootViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val step by vm.session.state.collectAsStateWithLifecycle()
    val unlocked by vm.unlocked.collectAsStateWithLifecycle()
    val pinChange by vm.pinChangeRequired.collectAsStateWithLifecycle()
    val qa = vm.quickAccess
    Surface(modifier = Modifier.fillMaxSize()) { PerUserScope(unlocked) {
        var showAccount by rememberSaveable { mutableStateOf(false) }
        val s = state
        val member = s?.operator as? Operator.Member
        when {
            s == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            s.settings.legacyCurrencyConflict -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                MessageCard(
                    "Este teléfono tiene importes guardados con otra moneda o con decimales. ${Branding.NAME} opera solo en " +
                        "pesos chilenos (CLP) sin decimales, así que no se puede operar hasta revisarlo con el administrador.",
                    isError = true,
                )
            }
            step is ShiftSession.State.Reviewing -> {
                val r = step as ShiftSession.State.Reviewing
                if (r.afterClose && qa != null) {
                    CloseReportScreen(shiftId = r.shiftId, onBack = vm::finishCloseAndLock, doneLabel = "Listo: cerrar sesión")
                } else {
                    CloseReportScreen(shiftId = r.shiftId, onBack = vm.session::finishReview, doneLabel = "Listo")
                }
            }
            // Nadie desbloqueó el teléfono (o quedó otra persona registrada): selección de perfil.
            qa != null && (member == null || member.userId != unlocked) -> AccessScreen(qa)
            // Sin servidor configurado no hay cuentas: se explica en la pantalla de cuenta.
            member == null -> AccountScreen(onBack = null)
            qa != null && pinChange -> ForcedPinChangeScreen(qa)
            showAccount -> AccountScreen(onBack = { showAccount = false })
            step == ShiftSession.State.Counting || step == ShiftSession.State.Closing -> CloseShiftScreen(currency = s.settings.currency)
            s.open == null -> {
                val lastOwn = s.closed.firstOrNull { it.userRef == member.userId && it.closeReport != null }
                OpeningScreen(
                    member = member, currency = s.settings.currency, onAccount = { showAccount = true },
                    onLastClose = lastOwn?.let { last -> { vm.session.review(last.id) } },
                )
            }
            s.open.userRef != member.userId -> ForeignShiftScreen(
                open = s.open,
                canClose = AccessPolicy.allows(member, Permission.CLOSE_OTHERS_SHIFT),
                onClose = vm.session::startClosing,
                onAccount = { showAccount = true },
            )
            else -> AppNavHost(settings = s.settings)
        }
    } }
}

/**
 * Las pantallas de cada persona viven en su propio almacén de ViewModels: al cambiar de
 * perfil o bloquear se descartan, y quien sigue no ve datos cargados por el anterior.
 */
@Composable
private fun PerUserScope(userId: String?, content: @Composable () -> Unit) {
    key(userId) {
        val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
        DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { content() }
    }
}
