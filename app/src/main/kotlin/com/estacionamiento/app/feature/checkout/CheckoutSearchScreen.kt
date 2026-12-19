package com.estacionamiento.app.feature.checkout

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import com.estacionamiento.app.ui.components.SectionTitle
import com.estacionamiento.app.ui.components.ChoiceOption
import com.estacionamiento.app.ui.components.ChoiceSelector
import com.estacionamiento.app.ui.components.MainActionButton
import com.estacionamiento.app.ui.components.rememberNow
import com.estacionamiento.app.feature.active.ActiveStayRow
import com.estacionamiento.core.CurrencySpec
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.AppIcons
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.ui.appViewModel
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.app.ui.components.formatDateTime
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.code.ScannedCode
import com.estacionamiento.domain.model.StayStatus
import kotlinx.coroutines.launch

class CheckoutSearchViewModel(private val repo: StayRepository) : ViewModel() {
    var code by mutableStateOf("")
    var plate by mutableStateOf("")
    var message by mutableStateOf<String?>(null)
        private set
    var plateResults by mutableStateOf<List<StayEntity>?>(null)
        private set
    /** Estancia encontrada: la pantalla navega a su detalle. */
    var found by mutableStateOf<Long?>(null)

    /** Interpreta un código tecleado o leído del QR. Nunca modifica datos. */
    fun lookup(raw: String) {
        message = null
        when (val parsed = QrPayload.parse(raw)) {
            is ScannedCode.Unknown -> message = "No es un ticket de este sistema."
            is ScannedCode.Invalid -> message = "Código incorrecto (error de lectura o de tecleo). Revíselo."
            is ScannedCode.Special -> message = "Es un ticket especial: busque primero el vehículo (QR, código o matrícula) y escriba este código en «Condición especial» de la pantalla de cobro."
            is ScannedCode.Stay -> viewModelScope.launch {
                val stay = repo.findByCode(parsed.code)
                when {
                    stay == null -> message = "Código ${PublicCode.display(parsed.code)} desconocido en este teléfono."
                    stay.status == StayStatus.CLOSED -> {
                        message = "El ticket ${PublicCode.display(stay.publicCode)} (${stay.plate}) ya salió el " +
                            "${stay.exitAt?.let(::formatDateTime)}. No se registró ningún cobro."
                        found = stay.id
                    }
                    stay.status == StayStatus.VOIDED -> message = "El ticket ${PublicCode.display(stay.publicCode)} está anulado."
                    else -> found = stay.id
                }
            }
        }
    }

    fun searchPlate() = viewModelScope.launch { plateResults = repo.searchActiveByPlate(plate) }
}

@Composable
fun CheckoutSearchScreen(
    currency: CurrencySpec,
    onOpenStay: (Long) -> Unit,
    onBack: () -> Unit,
    onScanQr: (() -> Unit)?,
    scannedCode: String?,
    onScannedCodeConsumed: () -> Unit,
) {
    val vm = appViewModel { CheckoutSearchViewModel(it.stayRepository) }
    LaunchedEffect(vm.found) {
        vm.found?.let { id -> vm.found = null; onOpenStay(id) }
    }
    LaunchedEffect(scannedCode) {
        if (scannedCode != null) { onScannedCodeConsumed(); vm.lookup(scannedCode) }
    }

    var byPlate by rememberSaveable { mutableStateOf(false) }
    val now = rememberNow()
    ScreenScaffold(title = "Procesar salida", onBack = onBack) {
        // 1. Escaneo del QR: la vía más rápida.
        if (onScanQr != null) {
            MainActionButton("Escanear QR del ticket", onScanQr, icon = AppIcons.Qr)
        }
        vm.message?.let { MessageCard(it, isError = true) }
        // 2. Sin QR: un solo campo, por código del ticket o por matrícula.
        SectionTitle("Buscar sin escanear")
        ChoiceSelector(
            listOf(ChoiceOption(false, "Código del ticket", AppIcons.Ticket), ChoiceOption(true, "Matrícula", AppIcons.Car)),
            selected = byPlate, onSelect = { byPlate = it }, perRow = 2,
        )
        val search = { if (byPlate) vm.searchPlate() else vm.lookup(vm.code) }
        OutlinedTextField(
            value = if (byPlate) vm.plate else vm.code,
            onValueChange = { if (byPlate) vm.plate = it.uppercase().take(14) else vm.code = it.uppercase().take(12) },
            label = { Text(if (byPlate) "Matrícula (completa o parte)" else "Código del ticket") },
            placeholder = { Text(if (byPlate) "ABCD12" else "ABCD-2345") },
            singleLine = true,
            textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
            modifier = Modifier.fillMaxWidth(),
        )
        FilledTonalButton(onClick = { search() }, modifier = Modifier.fillMaxWidth().heightIn(min = Dimens.secondaryAction)) {
            Icon(Icons.Filled.Search, contentDescription = null)
            Text(if (byPlate) "Buscar matrícula" else "Buscar código", modifier = Modifier.padding(start = Dimens.gapSmall))
        }
        if (byPlate) vm.plateResults?.let { results ->
            if (results.isEmpty()) MessageCard("Ningún vehículo activo coincide.")
            results.forEach { s -> ActiveStayRow(s, fromEarlierShift = false, currentTime = now, currency = currency) { onOpenStay(s.id) } }
        }
    }
}
