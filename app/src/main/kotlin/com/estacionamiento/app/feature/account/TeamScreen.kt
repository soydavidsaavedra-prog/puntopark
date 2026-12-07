package com.estacionamiento.app.feature.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.account.MemberRole
import com.estacionamiento.app.account.TeamMember
import com.estacionamiento.app.account.TeamRepository
import com.estacionamiento.app.account.quick.AccessResult
import com.estacionamiento.app.account.quick.QuickAccess
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.sync.AuthorUnsent
import com.estacionamiento.app.data.sync.UnsentAlert
import com.estacionamiento.app.feature.access.Avatar
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.AppCard
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.components.StatusChip
import com.estacionamiento.app.ui.components.StatusKind
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.quickaccess.PinPolicy
import com.estacionamiento.domain.quickaccess.VaultProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Equipo: el dueño registra el perfil (nombre y rol) de cada cuenta y la habilita en este
 * teléfono con un PIN inicial. Las cuentas de acceso (correo y contraseña) se crean en el
 * panel de Supabase; la app nunca usa claves de administración. RLS solo deja escribir al
 * dueño, y la app exige además que haya entrado con su contraseña (no solo con el PIN).
 */
class TeamViewModel(
    private val team: TeamRepository?,
    private val operators: OperatorRepository,
    private val quickAccess: QuickAccess?,
    openShiftUser: Flow<String?>,
    unsentByAuthor: Flow<List<AuthorUnsent>> = flowOf(emptyList()),
) : ViewModel() {
    var members by mutableStateOf<List<TeamMember>?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var info by mutableStateOf<String?>(null)
        private set
    var ownId by mutableStateOf<String?>(null)
        private set

    /** Quién tiene la caja abierta en este teléfono, para marcarlo en la lista. */
    val openShiftOwner: StateFlow<String?> = openShiftUser.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val onThisPhone: StateFlow<List<VaultProfile>>? = quickAccess?.profiles
    /** Lo que cada persona tiene aún por enviar desde este teléfono. */
    val unsent: StateFlow<List<AuthorUnsent>> = unsentByAuthor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Habilitar en este teléfono (cuenta ya creada en el panel de Supabase).
    var showEnable by mutableStateOf(false)
    var email by mutableStateOf("")
    var password by mutableStateOf("")
    var name by mutableStateOf("")
    var role by mutableStateOf(MemberRole.EMPLOYEE)
    var initialPin by mutableStateOf("")

    // Registro solo del perfil, con el código de cuenta (sin habilitar este teléfono).
    var newId by mutableStateOf("")
    var newName by mutableStateOf("")
    var newRole by mutableStateOf(MemberRole.EMPLOYEE)

    fun load() = act { t ->
        ownId = (operators.current() as? Operator.Member)?.userId
        quickAccess?.refreshProfiles()
        when (val r = t.list()) {
            is TeamRepository.Result.Ok -> members = r.value
            is TeamRepository.Result.Failed -> error = r.message
        }
    }

    /** Abre el formulario para habilitar o restablecer el PIN de [member] (o de alguien nuevo). */
    fun startEnable(member: TeamMember?) {
        showEnable = true
        email = ""; password = ""; initialPin = ""
        name = member?.displayName.orEmpty()
        role = member?.role?.takeIf { it != MemberRole.OWNER } ?: MemberRole.EMPLOYEE
        error = null; info = null
    }

    fun cancelEnable() {
        showEnable = false
        email = ""; password = ""; initialPin = ""
    }

    fun enable() = act { t ->
        val qa = quickAccess ?: run { error = "Esta versión no permite el acceso con PIN."; return@act }
        val own = ownId ?: return@act
        val pw = password
        val pin = initialPin
        password = ""; initialPin = ""
        when (val r = qa.enableWorker(t, own, email, pw, name, role, pin)) {
            is AccessResult.Ok -> {
                info = "«${r.value.displayName}» quedó habilitado en este teléfono como ${r.value.role.label}. " +
                    "Al entrar con el PIN inicial deberá elegir uno propio."
                showEnable = false
                email = ""; name = ""; role = MemberRole.EMPLOYEE
                reload(t)
            }
            is AccessResult.Denied -> error = r.message
            is AccessResult.Failed -> error = r.message
        }
    }

    fun add() = act { t ->
        val own = ownId ?: return@act
        when (val r = t.add(own, newId, newName, newRole)) {
            is TeamRepository.Result.Ok -> {
                info = "«${r.value.displayName}» quedó registrado como ${r.value.role.label}."
                newId = ""; newName = ""; newRole = MemberRole.EMPLOYEE
                reload(t)
            }
            is TeamRepository.Result.Failed -> error = r.message
        }
    }

    fun save(member: TeamMember) = act { t ->
        val own = ownId ?: return@act
        when (val r = t.update(own, member)) {
            is TeamRepository.Result.Ok -> {
                // Desactivar es lógico: el historial no cambia, pero ya no entra en este teléfono.
                val kept = if (!r.value.active) quickAccess?.forget(r.value.userId)?.notice() else null
                info = "Cambios guardados para «${r.value.displayName}»." + (kept?.let { " $it" } ?: "")
                reload(t)
            }
            is TeamRepository.Result.Failed -> error = r.message
        }
    }

    fun removeFromPhone(member: TeamMember) = act { _ ->
        val kept = quickAccess?.forget(member.userId)?.notice()
        info = "«${member.displayName}» ya no está habilitado en este teléfono. Su cuenta y su historial no cambian." +
            (kept?.let { " $it" } ?: "")
    }

    private suspend fun reload(t: TeamRepository) {
        (t.list() as? TeamRepository.Result.Ok)?.let { members = it.value }
    }

    private fun act(block: suspend (TeamRepository) -> Unit) {
        val t = team ?: run { error = "Esta versión de la app no tiene configurado el servidor."; return }
        if (busy) return
        busy = true
        error = null; info = null
        viewModelScope.launch {
            try {
                // Gestionar el equipo exige rol de dueño y haber entrado con contraseña.
                operators.permissionError(Permission.MANAGE_TEAM)?.let { error = it.message; return@launch }
                block(t)
            } finally {
                busy = false
            }
        }
    }
}

@Composable
fun TeamScreen(onBack: () -> Unit) {
    val vm = appViewModel { TeamViewModel(it.teamRepository, it.operatorRepository, it.quickAccess, it.shiftRepository.openUserRef(), it.unsentByAuthor) }
    LaunchedEffect(Unit) { vm.load() }
    val openOwner by vm.openShiftOwner.collectAsStateWithLifecycle()
    val phone = vm.onThisPhone?.collectAsStateWithLifecycle()?.value.orEmpty()
    val unsent by vm.unsent.collectAsStateWithLifecycle()
    ScreenScaffold(title = "Equipo", onBack = onBack) {
        vm.info?.let { Banner(it, BannerKind.SUCCESS) }
        vm.error?.let { MessageCard(it, isError = true) }

        if (vm.showEnable) {
            EnableForm(vm)
        } else {
            Button(onClick = { vm.startEnable(null) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text("Agregar trabajador a este teléfono")
            }
            Text(
                "Antes, crea su cuenta (correo y contraseña) en el panel de Supabase, en Authentication → Users. " +
                    "Aquí la registras con nombre, rol y un PIN inicial que la persona cambiará al entrar.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionTitle("Cuentas registradas")
        val list = vm.members
        when {
            list == null && vm.busy -> CircularProgressIndicator()
            list == null -> OutlinedButton(onClick = { vm.load() }, modifier = Modifier.fillMaxWidth()) { Text("Cargar equipo") }
            list.isEmpty() -> Text("Sin cuentas registradas.")
            else -> list.forEach { m ->
                MemberCard(
                    member = m,
                    isSelf = m.userId == vm.ownId,
                    hasOpenShift = m.userId == openOwner,
                    onPhone = phone.firstOrNull { it.userId == m.userId },
                    unsent = unsent.firstOrNull { it.userId == m.userId },
                    busy = vm.busy,
                    onSave = vm::save,
                    onResetPin = { vm.startEnable(m) },
                    onRemoveFromPhone = { vm.removeFromPhone(m) },
                )
            }
        }

        SectionTitle("Solo registrar el perfil")
        Text(
            "Si la persona usará otro teléfono: que inicie sesión allí y te muestre su código de cuenta.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(vm.newId, { vm.newId = it.trim() }, label = { Text("Código de cuenta") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(vm.newName, { vm.newName = it.take(80) }, label = { Text("Nombre y apellido") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        RolePicker(vm.newRole) { vm.newRole = it }
        OutlinedButton(onClick = { vm.add() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Registrar perfil") }
    }
}

@Composable
private fun EnableForm(vm: TeamViewModel) {
    AppCard {
        Text("Habilitar en este teléfono", style = MaterialTheme.typography.titleMedium)
        Text(
            "Usa el correo y la contraseña que creaste para esta persona en el panel. La contraseña no se guarda: " +
                "solo sirve para comprobar la cuenta con el servidor.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            vm.email, { vm.email = it }, label = { Text("Correo de la cuenta") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            vm.password, { vm.password = it }, label = { Text("Contraseña de la cuenta") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(vm.name, { vm.name = it.take(80) }, label = { Text("Nombre y apellido") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        RolePicker(vm.role, allowOwner = false) { vm.role = it }
        OutlinedTextField(
            vm.initialPin, { vm.initialPin = it.filter(Char::isDigit).take(PinPolicy.MAX_LENGTH) },
            label = { Text("PIN inicial (4 a 6 números)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "Entrégale el PIN inicial en persona. Al entrar por primera vez deberá cambiarlo.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.enable() }, enabled = !vm.busy) { Text("Guardar") }
            OutlinedButton(onClick = { vm.cancelEnable() }, enabled = !vm.busy) { Text("Cancelar") }
        }
        if (vm.busy) CircularProgressIndicator()
    }
}

@Composable
private fun MemberCard(
    member: TeamMember,
    isSelf: Boolean,
    hasOpenShift: Boolean,
    onPhone: VaultProfile?,
    unsent: AuthorUnsent?,
    busy: Boolean,
    onSave: (TeamMember) -> Unit,
    onResetPin: () -> Unit,
    onRemoveFromPhone: () -> Unit,
) {
    var role by remember(member) { mutableStateOf(member.role) }
    var active by remember(member) { mutableStateOf(member.active) }
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(member.displayName.ifBlank { "?" }, 44.dp)
            Column(Modifier.weight(1f)) {
                Text(member.displayName + if (isSelf) " (tú)" else "", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(member.role.label, style = MaterialTheme.typography.bodySmall)
            }
            StatusChip(if (member.active) StatusKind.SYNCED else StatusKind.CLOSED, if (member.active) "Activa" else "Inactiva")
        }
        if (hasOpenShift) StatusChip(StatusKind.PENDING, "Caja abierta en este teléfono")
        Text(
            when {
                onPhone == null -> "No habilitado en este teléfono"
                onPhone.hasPin && onPhone.hasSession -> "Habilitado en este teléfono con PIN"
                else -> "En este teléfono: debe ingresar con correo y contraseña"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        unsent?.let { u ->
            val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
            // Con el nombre del servidor; la línea dice si su sesión sigue aquí para enviarlas.
            Text(
                UnsentAlert.describe(u.copy(name = member.displayName)) { fmt.format(Date(it)) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(member.userId, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (isSelf) {
            Text("Tu propia cuenta de dueño no se modifica ni se desactiva desde aquí.", style = MaterialTheme.typography.bodySmall)
        } else if (member.role == MemberRole.OWNER) {
            Text("Las cuentas de dueño no se cambian desde la app.", style = MaterialTheme.typography.bodySmall)
        } else {
            RolePicker(role, allowOwner = true) { role = it }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = active, onCheckedChange = { active = it })
                Text(if (active) "Activa" else "Desactivada (sin acceso; su historial se conserva)")
            }
            if (role != member.role || active != member.active) {
                Button(onClick = { onSave(member.copy(role = role, active = active)) }, enabled = !busy) { Text("Guardar cambios") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (member.active) TextButton(onClick = onResetPin, enabled = !busy) { Text(if (onPhone == null) "Habilitar aquí" else "Restablecer PIN") }
                if (onPhone != null) TextButton(onClick = onRemoveFromPhone, enabled = !busy) { Text("Quitar de este teléfono") }
            }
        }
    }
    HorizontalDivider(Modifier.fillMaxWidth())
}

@Composable
private fun RolePicker(selected: MemberRole, allowOwner: Boolean = false, onSelect: (MemberRole) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MemberRole.entries.filter { allowOwner || it != MemberRole.OWNER }.forEach { r ->
            FilterChip(selected = selected == r, onClick = { onSelect(r) }, label = { Text(r.label) })
        }
    }
}
