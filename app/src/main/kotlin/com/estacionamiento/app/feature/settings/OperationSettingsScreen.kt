package com.estacionamiento.app.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.components.ScreenScaffold
import kotlinx.coroutines.launch

/**
 * Ajustes de operación (solo el dueño). El nombre y la moneda son fijos
 * ([Branding]): no hay configuración inicial ni cambio de moneda.
 */
@Composable
fun OperationSettingsScreen(settings: ParkingSettings, onBack: () -> Unit) {
    val repo = LocalAppContainer.current.settingsRepository
    val scope = rememberCoroutineScope()
    ScreenScaffold(title = "Ajustes de operación", onBack = onBack) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
            Text(
                "${Branding.NAME} · importes en pesos chilenos (CLP), sin decimales.",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Permitir salida con saldo pendiente")
                Text("Si está desactivado, la salida exige cobrar el total.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = settings.allowPendingBalance,
                onCheckedChange = { allow -> scope.launch { repo.setAllowPendingBalance(allow) } },
            )
        }
    }
}
