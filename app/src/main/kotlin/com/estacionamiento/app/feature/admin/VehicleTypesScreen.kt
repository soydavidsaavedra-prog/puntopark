package com.estacionamiento.app.feature.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.VehicleTypeEntity
import com.estacionamiento.app.data.repository.VehicleTypeRepository
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.ConfirmDialog
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.core.AppResult
import kotlinx.coroutines.launch

class VehicleTypesViewModel(private val repo: VehicleTypeRepository) : ViewModel() {
    val all = repo.all
    var newName by mutableStateOf("")
    var error by mutableStateOf<String?>(null)

    fun add() = viewModelScope.launch {
        when (val r = repo.save(null, newName)) {
            is AppResult.Ok -> { newName = ""; error = null }
            is AppResult.Err -> error = r.error.message
        }
    }

    fun rename(id: Long, name: String) = viewModelScope.launch {
        (repo.save(id, name) as? AppResult.Err)?.let { error = it.error.message }
    }

    fun setActive(id: Long, active: Boolean) = viewModelScope.launch {
        (repo.setActive(id, active) as? AppResult.Err)?.let { error = it.error.message }
    }
}

/** Categorías de vehículo. Solo nombres: los precios se definen en cada tarifa. */
@Composable
fun VehicleTypesScreen(onBack: () -> Unit) {
    val vm = appViewModel { VehicleTypesViewModel(it.vehicleTypeRepository) }
    val types by vm.all.collectAsState(initial = null)
    var editing by remember { mutableStateOf<VehicleTypeEntity?>(null) }

    ScreenScaffold(title = "Tipos de vehículo", onBack = onBack) {
        Text("Una tarifa puede asociarse a un tipo; al registrar el ingreso, elegir el tipo sugiere su tarifa. Los tipos no se borran: se desactivan.")
        vm.error?.let { MessageCard(it, isError = true) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(vm.newName, { vm.newName = it.take(40) }, label = { Text("Nuevo tipo") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = { vm.add() }, enabled = vm.newName.isNotBlank()) { Text("Agregar") }
        }
        val list = types
        when {
            list == null -> Text("Cargando…")
            list.isEmpty() -> Text("No hay tipos de vehículo.")
            else -> list.forEach { t ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t.name + if (t.active) "" else " (inactivo)", modifier = Modifier.weight(1f))
                        TextButton(onClick = { editing = t }) { Text("Renombrar") }
                        Switch(checked = t.active, onCheckedChange = { vm.setActive(t.id, it) })
                    }
                }
            }
        }
    }

    editing?.let { t ->
        var name by remember(t.id) { mutableStateOf(t.name) }
        ConfirmDialog(
            title = "Renombrar tipo", text = "Las estancias ya registradas conservan el nombre anterior.", confirmLabel = "Guardar",
            confirmEnabled = name.isNotBlank(),
            onConfirm = { vm.rename(t.id, name); editing = null }, onDismiss = { editing = null },
            extraContent = { OutlinedTextField(name, { name = it.take(40) }, label = { Text("Nombre") }, singleLine = true) },
        )
    }
}
