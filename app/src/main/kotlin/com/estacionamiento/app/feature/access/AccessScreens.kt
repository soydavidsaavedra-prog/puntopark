package com.estacionamiento.app.feature.access

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.account.quick.AccessResult
import com.estacionamiento.app.account.quick.PendingLogin
import com.estacionamiento.app.account.quick.QuickAccess
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.BrandLogo
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.components.formatTime
import com.estacionamiento.app.ui.components.rememberNow
import com.estacionamiento.app.ui.theme.Brand
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.quickaccess.PinLockout
import com.estacionamiento.domain.quickaccess.PinPolicy
import com.estacionamiento.domain.quickaccess.VaultProfile
import kotlinx.coroutines.launch

/**
 * Entrada al teléfono compartido: elegir perfil → PIN (o correo y contraseña) → operar.
 * El estado sensible (PIN tecleado, contraseña) se borra al cambiar de paso.
 */
class AccessViewModel(private val qa: QuickAccess) : ViewModel() {
    sealed interface Step {
        data object Select : Step
        data class Pin(val profile: VaultProfile) : Step
        /** [profile] = perfil elegido (olvidó su PIN o debe reingresar); null = cualquier cuenta. */
        data class Password(val profile: VaultProfile?) : Step
        data class NewPin(val login: PendingLogin) : Step
    }

    var step by mutableStateOf<Step>(Step.Select)
        private set
    var pin by mutableStateOf("")
        private set
    var showPin by mutableStateOf(false)
    var email by mutableStateOf("")
    var password by mutableStateOf("")
    var newPin by mutableStateOf("")
    var confirmPin by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var lockedUntil by mutableStateOf<Long?>(null)
        private set

    val profiles = qa.profiles
    val notice = qa.notice

    /** Cada vez que se muestra la pantalla: vuelve a la selección sin restos del anterior. */
    fun reset() {
        (step as? Step.NewPin)?.let { qa.discard(it.login) }
        go(Step.Select)
        email = ""
        viewModelScope.launch { qa.refreshProfiles() }
    }

    fun select(p: VaultProfile) {
        qa.clearNotice()
        go(if (p.hasPin && p.hasSession) Step.Pin(p) else Step.Password(p))
        lockedUntil = PinLockout.lockedUntil(p.lock, System.currentTimeMillis())
    }

    fun usePassword(profile: VaultProfile?) {
        qa.clearNotice()
        go(Step.Password(profile))
    }

    fun cancel() = reset()

    fun digit(d: Char) {
        if (pin.length < PinPolicy.MAX_LENGTH) pin += d
        error = null
    }

    fun backspace() {
        pin = pin.dropLast(1)
    }

    fun submitPin() {
        val p = (step as? Step.Pin)?.profile ?: return
        if (pin.length < PinPolicy.MIN_LENGTH) { error = "El PIN tiene entre 4 y 6 números."; return }
        val typed = pin
        pin = ""
        launchBusy {
            when (val r = qa.unlockWithPin(p.userId, typed)) {
                is AccessResult.Ok -> go(Step.Select)
                is AccessResult.Denied -> { error = r.message; lockedUntil = r.lockedUntil }
                is AccessResult.Failed -> {
                    error = r.message
                    qa.profiles.value.firstOrNull { it.userId == p.userId }?.let { updated ->
                        if (!updated.hasPin || !updated.hasSession) step = Step.Password(updated)
                    }
                }
            }
        }
    }

    fun submitPassword() {
        val s = step as? Step.Password ?: return
        val pw = password
        password = ""
        launchBusy {
            when (val r = qa.signInWithPassword(email, pw, s.profile?.userId)) {
                is AccessResult.Ok -> { email = ""; go(Step.NewPin(r.value)) }
                is AccessResult.Denied -> error = r.message
                is AccessResult.Failed -> error = r.message
            }
        }
    }

    /** [skip]: solo el dueño puede seguir sin PIN nuevo. */
    fun submitNewPin(skip: Boolean) {
        val login = (step as? Step.NewPin)?.login ?: return
        val chosen = if (skip) null else newPin
        if (!skip) {
            PinPolicy.problem(newPin)?.let { error = it; return }
            if (newPin != confirmPin) { error = "Los dos PIN no coinciden."; return }
        }
        launchBusy {
            when (val r = qa.completePasswordLogin(login, chosen)) {
                is AccessResult.Ok -> go(Step.Select)
                is AccessResult.Denied -> error = r.message
                is AccessResult.Failed -> error = r.message
            }
        }
    }

    private fun go(s: Step) {
        step = s
        pin = ""; showPin = false; password = ""; newPin = ""; confirmPin = ""
        error = null; lockedUntil = null
    }

    private fun launchBusy(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch { try { block() } finally { busy = false } }
    }
}

/** Pantalla de entrada cuando nadie tiene el teléfono desbloqueado. */
@Composable
fun AccessScreen(qa: QuickAccess) {
    val vm = appViewModel { AccessViewModel(qa) }
    LaunchedEffect(Unit) { vm.reset() }
    when (val s = vm.step) {
        AccessViewModel.Step.Select -> ProfileSelect(vm)
        is AccessViewModel.Step.Pin -> PinEntry(vm, s.profile)
        is AccessViewModel.Step.Password -> PasswordEntry(vm, s.profile)
        is AccessViewModel.Step.NewPin -> NewPinEntry(vm, s.login)
    }
}

@Composable
private fun ProfileSelect(vm: AccessViewModel) {
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val now = rememberNow(5_000)
    ScreenScaffold(title = Branding.NAME, onBack = null) {
        BrandLogo(modifier = Modifier.align(Alignment.CenterHorizontally), maxWidth = 200.dp)
        Text("¿Quién va a operar?", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        notice?.let { Banner(it, BannerKind.WARNING) }
        if (profiles.isEmpty()) {
            Banner(
                "Aún no hay perfiles en este teléfono. El dueño ingresa con su correo y contraseña y habilita a cada trabajador desde «Equipo».",
            )
        }
        profiles.forEach { p -> ProfileCard(p, now) { vm.select(p) } }
        SectionTitle("Otra cuenta")
        OutlinedButton(onClick = { vm.usePassword(null) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text("Ingresar con correo y contraseña")
        }
        Text(
            "Cada persona entra con su propio perfil: todo lo que registre queda a su nombre.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ProfileCard(p: VaultProfile, now: Long, onClick: () -> Unit) {
    val locked = PinLockout.lockedUntil(p.lock, now)
    val status = when {
        !p.hasSession || !p.hasPin -> "Ingresa con correo y contraseña"
        locked != null -> "Bloqueado hasta las ${formatTime(locked)}"
        else -> null
    }
    AppCard(onClick = onClick, modifier = Modifier.semantics { contentDescription = "Perfil de ${p.displayName}, ${p.role.label}" }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Avatar(p.displayName, 52.dp)
            Column(Modifier.weight(1f)) {
                Text(p.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(roleLabel(p.role), style = MaterialTheme.typography.bodyMedium, color = Brand.Blue)
                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (locked != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

fun roleLabel(role: StaffRole): String = when (role) {
    StaffRole.OWNER -> "Dueño"
    StaffRole.SUPERVISOR -> "Supervisora"
    StaffRole.EMPLOYEE -> "Empleado"
}

fun initials(name: String): String =
    name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

/** Círculo azul corporativo con las iniciales. */
@Composable
fun Avatar(name: String, size: Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Brand.Blue), contentAlignment = Alignment.Center) {
        Text(initials(name), color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun PinEntry(vm: AccessViewModel, p: VaultProfile) {
    val now = rememberNow(1_000)
    val lockedUntil = vm.lockedUntil?.takeIf { it > now }
    ScreenScaffold(title = "Ingresa tu PIN", onBack = vm::cancel) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Avatar(p.displayName, 56.dp)
            Column {
                Text(p.displayName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(roleLabel(p.role), style = MaterialTheme.typography.bodyMedium, color = Brand.Blue)
            }
        }
        PinDots(vm.pin, vm.showPin)
        vm.error?.let { Banner(it, BannerKind.ERROR) }
        lockedUntil?.let { Banner("Podrás intentarlo de nuevo a las ${formatTime(it)}.", BannerKind.WARNING) }
        Keypad(
            enabled = !vm.busy && lockedUntil == null,
            canSubmit = vm.pin.length >= PinPolicy.MIN_LENGTH,
            onDigit = vm::digit,
            onBackspace = vm::backspace,
            onSubmit = vm::submitPin,
        )
        if (vm.busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { vm.showPin = !vm.showPin }) { Text(if (vm.showPin) "Ocultar PIN" else "Mostrar PIN") }
            TextButton(onClick = { vm.usePassword(p) }) { Text("Olvidé mi PIN") }
        }
        OutlinedButton(onClick = vm::cancel, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Cancelar") }
    }
}

@Composable
private fun PinDots(pin: String, show: Boolean) {
    Row(
        Modifier.fillMaxWidth().semantics { contentDescription = "${pin.length} números ingresados" },
        horizontalArrangement = Arrangement.Center,
    ) {
        repeat(PinPolicy.MAX_LENGTH) { i ->
            val filled = i < pin.length
            Box(
                Modifier.size(36.dp).clip(CircleShape)
                    .background(if (filled) Brand.Blue else MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (filled && show) Text(pin[i].toString(), color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
            if (i < PinPolicy.MAX_LENGTH - 1) Spacer(Modifier.width(10.dp))
        }
    }
}

/** Teclado numérico grande, pensado para usarse de pie y con prisa. */
@Composable
private fun Keypad(enabled: Boolean, canSubmit: Boolean, onDigit: (Char) -> Unit, onBackspace: () -> Unit, onSubmit: () -> Unit) {
    val rows = listOf("123", "456", "789")
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { d -> KeyButton(d.toString(), enabled) { onDigit(d) } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            KeyButton("Borrar", enabled, tonal = true, onClick = onBackspace)
            KeyButton("0", enabled) { onDigit('0') }
            KeyButton("Entrar", enabled && canSubmit, primary = true, onClick = onSubmit)
        }
    }
}

@Composable
private fun RowScope.KeyButton(
    label: String,
    enabled: Boolean,
    tonal: Boolean = false,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val m = Modifier.weight(1f).height(64.dp)
    val text: @Composable () -> Unit = {
        Text(label, style = if (label.length == 1) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
    when {
        primary -> Button(onClick = onClick, enabled = enabled, modifier = m, shape = MaterialTheme.shapes.medium) { text() }
        tonal -> FilledTonalButton(onClick = onClick, enabled = enabled, modifier = m, shape = MaterialTheme.shapes.medium) { text() }
        else -> OutlinedButton(onClick = onClick, enabled = enabled, modifier = m, shape = MaterialTheme.shapes.medium) { text() }
    }
}

@Composable
private fun PasswordEntry(vm: AccessViewModel, p: VaultProfile?) {
    ScreenScaffold(title = "Correo y contraseña", onBack = vm::cancel) {
        if (p != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Avatar(p.displayName, 48.dp)
                Text(p.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Text(
                "Ingresa con el correo y la contraseña de tu cuenta. Después eliges un PIN nuevo para este teléfono.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                "El dueño entra aquí con su cuenta. Quien usa este teléfono por primera vez también, y luego elige su PIN.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        vm.error?.let { Banner(it, BannerKind.ERROR) }
        OutlinedTextField(
            value = vm.email, onValueChange = { vm.email = it }, label = { Text("Correo") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = vm.password, onValueChange = { vm.password = it }, label = { Text("Contraseña") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = vm::submitPassword, enabled = !vm.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("Entrar") }
        if (vm.busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        OutlinedButton(onClick = vm::cancel, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Cancelar") }
        Text(
            "¿No tienes la contraseña? Pídela al dueño: la asigna en el panel de administración.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NewPinEntry(vm: AccessViewModel, login: PendingLogin) {
    ScreenScaffold(title = "Elige tu PIN", onBack = vm::cancel) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Avatar(login.displayName, 48.dp)
            Column {
                Text(login.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(roleLabel(login.role), style = MaterialTheme.typography.bodyMedium, color = Brand.Blue)
            }
        }
        PinForm(vm.newPin, { vm.newPin = it }, vm.confirmPin, { vm.confirmPin = it }, vm.error)
        Button(onClick = { vm.submitNewPin(skip = false) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text("Guardar PIN y entrar")
        }
        if (!login.pinRequired) {
            OutlinedButton(onClick = { vm.submitNewPin(skip = true) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Entrar sin cambiar el PIN")
            }
            Text(
                "Como dueño puedes entrar siempre con tu contraseña. Con PIN podrás operar sin conexión, pero Equipo, " +
                    "tarifas, métodos de pago y restaurar copias te pedirán la contraseña.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (vm.busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        OutlinedButton(onClick = vm::cancel, modifier = Modifier.fillMaxWidth()) { Text("Cancelar") }
    }
}

/** Dos campos de PIN (nuevo y confirmación) con las reglas a la vista. */
@Composable
fun PinForm(pin: String, onPin: (String) -> Unit, confirm: String, onConfirm: (String) -> Unit, error: String?) {
    Text(
        "De 4 a 6 números. No uses secuencias (1234), números repetidos (1111) ni el PIN de otra persona. No lo compartas.",
        style = MaterialTheme.typography.bodyMedium,
    )
    error?.let { Banner(it, BannerKind.ERROR) }
    val digits: (String) -> String = { it.filter(Char::isDigit).take(PinPolicy.MAX_LENGTH) }
    OutlinedTextField(
        value = pin, onValueChange = { onPin(digits(it)) }, label = { Text("PIN nuevo") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = confirm, onValueChange = { onConfirm(digits(it)) }, label = { Text("Repite el PIN") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth(),
    )
}

/** Quien entró con el PIN inicial del dueño elige el suyo antes de operar. */
@Composable
fun ForcedPinChangeScreen(qa: QuickAccess) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ScreenScaffold(title = "Cambia tu PIN", onBack = null) {
        Banner("El PIN que tienes lo puso el dueño. Elige uno propio para seguir.", BannerKind.INFO)
        PinForm(pin, { pin = it }, confirm, { confirm = it }, error)
        Button(
            onClick = {
                error = PinPolicy.problem(pin) ?: if (pin != confirm) "Los dos PIN no coinciden." else null
                if (error == null && !busy) {
                    busy = true
                    scope.launch {
                        when (val r = qa.changeOwnPin(pin)) {
                            is AccessResult.Ok -> Unit
                            is AccessResult.Denied -> error = r.message
                            is AccessResult.Failed -> error = r.message
                        }
                        pin = ""; confirm = ""; busy = false
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text("Guardar PIN") }
        OutlinedButton(onClick = { scope.launch { qa.lock("cambio_de_pin_cancelado") } }, modifier = Modifier.fillMaxWidth()) {
            Text("Salir sin cambiarlo")
        }
    }
}
