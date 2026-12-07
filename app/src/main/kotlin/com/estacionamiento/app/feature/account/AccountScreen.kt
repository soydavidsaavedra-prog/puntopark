package com.estacionamiento.app.feature.account

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.account.AccountRepository
import com.estacionamiento.app.account.AccountResult
import com.estacionamiento.app.account.AccountRules
import com.estacionamiento.app.account.AccountUser
import com.estacionamiento.app.account.RoleCheck
import com.estacionamiento.app.account.quick.AccessResult
import com.estacionamiento.app.account.quick.QuickAccess
import com.estacionamiento.app.feature.access.PinForm
import com.estacionamiento.domain.quickaccess.PinPolicy
import com.estacionamiento.domain.quickaccess.UnlockMethod
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.LabeledValue
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import kotlinx.coroutines.launch

/**
 * Cuenta en la nube del dueño (fase 5). Es opcional: requiere conexión, y nada de
 * lo que pase aquí bloquea ni cambia la operación local del estacionamiento.
 * Solo inicia y cierra sesión; la recuperación por correo está aplazada y las
 * contraseñas las asigna el administrador.
 */
class AccountViewModel(
    private val repository: AccountRepository?,
    private val operators: OperatorRepository,
    private val config: ConfigDownload?,
    private val quickAccess: QuickAccess? = null,
) : ViewModel() {
    enum class Mode { NOT_CONFIGURED, LOADING, SIGNED_OUT, SIGNED_IN }

    var mode by mutableStateOf(if (repository == null) Mode.NOT_CONFIGURED else Mode.LOADING)
        private set
    var email by mutableStateOf("")
    var password by mutableStateOf("")
    var user by mutableStateOf<AccountUser?>(null)
        private set
    /** null mientras se consulta el servidor. */
    var role by mutableStateOf<RoleCheck?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var info by mutableStateOf<String?>(null)
        private set
    /** Entró con su PIN (no con contraseña): las acciones críticas piden confirmar. */
    var enteredWithPin by mutableStateOf(false)
        private set
    var currentPin by mutableStateOf("")
    var newPin by mutableStateOf("")
    var confirmPin by mutableStateOf("")
    var confirmPassword by mutableStateOf("")

    /** Resultado de la última descarga de configuración (texto para mostrar). */
    var configMessage by mutableStateOf<Pair<String, Boolean>?>(null)
        private set

    init {
        launchAction { repo ->
            when (val r = repo.restoreSession()) {
                is AccountResult.Ok -> r.value?.let { signedIn(repo, it) } ?: showMode(Mode.SIGNED_OUT)
                is AccountResult.Failed -> { mode = Mode.SIGNED_OUT; error = r.error.message }
            }
        }
    }

    fun signIn() {
        AccountRules.emailProblem(email)?.let { error = it; return }
        if (password.isEmpty()) { error = "Escribe la contraseña."; return }
        launchAction { repo ->
            when (val r = repo.signIn(email, password)) {
                is AccountResult.Ok -> signedIn(repo, r.value)
                is AccountResult.Failed -> error = r.error.message
            }
            password = ""
        }
    }

    fun refreshRole() {
        val current = user ?: return
        launchAction { repo -> role = null; applyRole(current, repo.checkRole(current)) }
    }

    /** Descarga tarifas y métodos de pago del servidor; si algo falla, no cambia nada. */
    fun downloadConfig() {
        val c = config ?: return
        launchAction { _ ->
            configMessage = null
            configMessage = c.run()
        }
    }

    /** Cambia el PIN propio: primero comprueba el vigente (cuenta como intento). */
    fun changePin() {
        val qa = quickAccess ?: return
        PinPolicy.problem(newPin)?.let { error = it; return }
        if (newPin != confirmPin) { error = "Los dos PIN no coinciden."; return }
        val old = currentPin
        val chosen = newPin
        currentPin = ""; newPin = ""; confirmPin = ""
        launchAction { _ ->
            when (val r = qa.checkOwnPin(old)) {
                is AccessResult.Ok -> when (val c = qa.changeOwnPin(chosen)) {
                    is AccessResult.Ok -> info = "PIN cambiado."
                    is AccessResult.Denied -> error = c.message
                    is AccessResult.Failed -> error = c.message
                }
                is AccessResult.Denied -> error = r.message
                is AccessResult.Failed -> error = r.message
            }
        }
    }

    /** El dueño que entró con PIN confirma con su contraseña para las acciones críticas. */
    fun confirmWithPassword() {
        val qa = quickAccess ?: return
        val u = user ?: return
        val pw = confirmPassword
        confirmPassword = ""
        launchAction { _ ->
            when (val r = qa.signInWithPassword(u.email.ifEmpty { email }, pw, expectedUserId = u.id)) {
                is AccessResult.Ok -> when (val c = qa.completePasswordLogin(r.value, null)) {
                    is AccessResult.Ok -> { enteredWithPin = false; info = "Identidad confirmada con tu contraseña." }
                    is AccessResult.Denied -> error = c.message
                    is AccessResult.Failed -> error = c.message
                }
                is AccessResult.Denied -> error = r.message
                is AccessResult.Failed -> error = r.message
            }
        }
    }

    /** Quita el perfil propio de este teléfono (sesión y PIN). La cuenta y su historial no cambian. */
    fun forgetThisPhone() {
        val qa = quickAccess ?: return
        val u = user ?: return
        launchAction { _ -> qa.forget(u.id) }
    }

    fun signOut() {
        quickAccess?.let { qa ->
            // Teléfono compartido: vuelve a la selección de perfil. La caja no se cierra.
            launchAction { _ -> qa.lock("cierre_de_sesion") }
            return
        }
        launchAction { repo ->
            repo.signOut()
            operators.clear("cierre_de_sesion")
            user = null
            role = null
            mode = Mode.SIGNED_OUT
            info = "Sesión cerrada en este teléfono."
        }
    }

    private suspend fun signedIn(repo: AccountRepository, u: AccountUser) {
        user = u
        email = u.email
        mode = Mode.SIGNED_IN
        role = null
        applyRole(u, repo.checkRole(u))
    }

    /**
     * El rol del servidor decide quién queda como autor de las operaciones de este teléfono.
     * Sin respuesta del servidor se mantiene la última verificación (operación sin conexión).
     */
    private suspend fun applyRole(u: AccountUser, check: RoleCheck) {
        role = check
        // Se conserva cómo entró (PIN o contraseña): consultar el rol no confirma la identidad.
        val method = operators.unlockMethod()
        enteredWithPin = method == UnlockMethod.PIN
        when (check) {
            is RoleCheck.Owner -> operators.setVerified(u.id, check.displayName, StaffRole.OWNER, method)
            is RoleCheck.OtherRole -> operators.setVerified(u.id, check.displayName, StaffRole.valueOf(check.role.name), method)
            is RoleCheck.Inactive -> quickAccess?.forget(u.id) ?: operators.clear("cuenta_desactivada")
            RoleCheck.NoProfile -> quickAccess?.forget(u.id) ?: operators.clear("cuenta_sin_perfil")
            is RoleCheck.Unavailable -> Unit
        }
    }

    val hasQuickAccess: Boolean get() = quickAccess != null

    private fun showMode(m: Mode) { mode = m }

    private fun clearMessages() { error = null; info = null }

    /** Ejecuta una acción de red sin bloquear la interfaz; ignora toques repetidos. */
    private fun launchAction(block: suspend (AccountRepository) -> Unit) {
        val repo = repository ?: return
        if (busy) return
        busy = true
        clearMessages()
        viewModelScope.launch {
            try { block(repo) } finally { busy = false }
        }
    }
}

@Composable
fun AccountScreen(onBack: (() -> Unit)?) {
    val vm = appViewModel { c ->
        AccountViewModel(
            c.accountRepository,
            c.operatorRepository,
            c.configGateway?.let { ConfigDownload(it, c.configRepository, c.settingsRepository) },
            c.quickAccess,
        )
    }
    ScreenScaffold(title = "Cuenta", onBack = onBack) {
        // Sin volver atrás = pantalla de entrada: sin sesión no se opera.
        if (onBack == null) {
            com.estacionamiento.app.ui.components.BrandLogo(maxWidth = 200.dp)
            MessageCard("Inicia sesión con tu cuenta para operar. Sin sesión no se registran ingresos, cobros ni caja.")
        }
        Text(
            "Cada trabajador inicia sesión con su propia cuenta: sus ingresos, cobros, turnos y anulaciones quedan a su nombre. " +
                "Sin conexión, el teléfono sigue con la última cuenta verificada.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        vm.info?.let { MessageCard(it) }
        vm.error?.let { MessageCard(it, isError = true) }

        when (vm.mode) {
            AccountViewModel.Mode.NOT_CONFIGURED -> MessageCard(
                "Esta versión de la app no tiene configurado el servidor, así que la cuenta no está disponible.",
            )
            AccountViewModel.Mode.LOADING -> CircularProgressIndicator()
            AccountViewModel.Mode.SIGNED_OUT -> SignInForm(vm)
            AccountViewModel.Mode.SIGNED_IN -> SignedIn(vm)
        }
        if (vm.busy && vm.mode != AccountViewModel.Mode.LOADING) CircularProgressIndicator()
    }
}

@Composable
private fun SignInForm(vm: AccountViewModel) {
    Text("Iniciar sesión", style = MaterialTheme.typography.titleMedium)
    EmailField(vm)
    PasswordField("Contraseña", vm.password) { vm.password = it }
    Button(onClick = vm::signIn, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Entrar") }
    Text(
        "¿No tienes contraseña o la olvidaste? Pídesela al administrador del sistema.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SignedIn(vm: AccountViewModel) {
    val u = vm.user ?: return
    LabeledValue("Correo", u.email)
    val (text, highlight) = when (val r = vm.role) {
        null -> "Consultando el rol en el servidor…" to false
        is RoleCheck.Owner -> "${r.displayName} · Dueño" to true
        is RoleCheck.OtherRole -> "${r.displayName} · ${r.role.label}" to true
        is RoleCheck.Inactive -> "${r.displayName} · cuenta desactivada. No tiene permisos." to false
        RoleCheck.NoProfile -> "Esta cuenta no tiene perfil en el sistema, así que no tiene permisos." to false
        is RoleCheck.Unavailable -> "No se pudo consultar el rol: ${r.message}" to false
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (highlight) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("Rol según el servidor", style = MaterialTheme.typography.labelMedium)
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
    LabeledValue("Código de cuenta", u.id)
    Text(
        "Si eres nuevo en el equipo, muéstrale este código al dueño para que te registre en «Equipo».",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(onClick = vm::refreshRole, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Volver a consultar el rol") }
    val r = vm.role
    if (r is RoleCheck.Owner || r is RoleCheck.OtherRole) {
        Text("Configuración del servidor", style = MaterialTheme.typography.titleMedium)
        Text(
            "Descarga las tarifas y métodos de pago que administra el servidor. Si la respuesta está incompleta o no es válida, " +
                "el teléfono sigue con la configuración que tiene. Los tipos de vehículo, convenios y tickets especiales siguen siendo locales.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        vm.configMessage?.let { (text, ok) -> MessageCard(text, isError = !ok) }
        OutlinedButton(onClick = vm::downloadConfig, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
            Text("Descargar configuración del servidor")
        }
    }
    if (vm.enteredWithPin && r is RoleCheck.Owner) {
        Text("Confirmar con contraseña", style = MaterialTheme.typography.titleMedium)
        Text(
            "Entraste con tu PIN. Para Equipo, tarifas, métodos de pago y restaurar copias confirma con tu contraseña.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PasswordField("Contraseña", vm.confirmPassword) { vm.confirmPassword = it }
        OutlinedButton(onClick = vm::confirmWithPassword, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Confirmar") }
    }
    if (vm.hasQuickAccess) {
        Text("Mi PIN en este teléfono", style = MaterialTheme.typography.titleMedium)
        PasswordField("PIN actual", vm.currentPin) { vm.currentPin = it.filter(Char::isDigit).take(PinPolicy.MAX_LENGTH) }
        PinForm(vm.newPin, { vm.newPin = it }, vm.confirmPin, { vm.confirmPin = it }, null)
        OutlinedButton(onClick = vm::changePin, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Cambiar PIN") }
        OutlinedButton(onClick = vm::forgetThisPhone, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
            Text("Quitar mi perfil de este teléfono")
        }
    }
    Button(onClick = vm::signOut, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
        Text(if (vm.hasQuickAccess) "Cerrar sesión y cambiar de usuario" else "Cerrar sesión")
    }
    if (vm.hasQuickAccess) {
        Text(
            "Cerrar sesión no cierra la caja. Mientras siga abierta, nadie más puede operar hasta que la supervisora o el dueño la cierre.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmailField(vm: AccountViewModel) {
    OutlinedTextField(
        value = vm.email,
        onValueChange = { vm.email = it },
        label = { Text("Correo") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PasswordField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}
