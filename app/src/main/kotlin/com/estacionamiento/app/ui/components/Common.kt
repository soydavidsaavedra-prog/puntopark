package com.estacionamiento.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.printer.escpos.QrMatrix
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dateTime = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
private val timeOnly = DateTimeFormatter.ofPattern("HH:mm")

/** Hora local del teléfono para un instante guardado en UTC. */
fun formatDateTime(millis: Long): String = dateTime.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
fun formatTime(millis: Long): String = timeOnly.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

/** Instante actual que se refresca cada [intervalMillis]; los tiempos se derivan de la hora de entrada guardada. */
@Composable
fun rememberNow(intervalMillis: Long = 15_000): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(intervalMillis) {
        while (true) {
            now = System.currentTimeMillis()
            delay(intervalMillis)
        }
    }
    return now
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenScaffold(
    title: String,
    onBack: (() -> Unit)?,
    floatingActionButton: @Composable () -> Unit = {},
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                    navigationIconContentColor = MaterialTheme.colorScheme.primary,
                ),
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver") }
                    }
                },
            )
        },
        floatingActionButton = floatingActionButton,
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val base = Modifier.fillMaxSize().padding(padding)
        Column(
            modifier = (if (scrollable) base.verticalScroll(rememberScrollState()) else base).padding(Dimens.screenPadding),
            verticalArrangement = Arrangement.spacedBy(Dimens.gap),
            content = content,
        )
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
    confirmEnabled: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text)
                extraContent?.invoke()
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

/** Aviso o error de una pantalla. Usa el estilo compartido de [Banner]. */
@Composable
fun MessageCard(text: String, isError: Boolean = false) {
    Banner(text, if (isError) BannerKind.ERROR else BannerKind.INFO)
}

@Composable
fun LabeledValue(label: String, value: String, strong: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = if (strong) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            fontWeight = if (strong) FontWeight.Bold else null,
        )
    }
}

/** Tono visual del estado de un ticket impreso; se muestra siempre con [shortLabel] como texto. */
fun PrintStatus.statusKind(): StatusKind = when (this) {
    PrintStatus.ERROR -> StatusKind.PRINT_ERROR
    PrintStatus.PENDING, PrintStatus.SENDING -> StatusKind.PENDING
    PrintStatus.SENT_UNCONFIRMED, PrintStatus.CONFIRMED -> StatusKind.PAID
    PrintStatus.CANCELLED -> StatusKind.CLOSED
}

fun PrintStatus.shortLabel(): String = when (this) {
    PrintStatus.PENDING -> "Impresión pendiente"
    PrintStatus.SENDING -> "Enviando"
    PrintStatus.SENT_UNCONFIRMED, PrintStatus.CONFIRMED -> "Impreso"
    PrintStatus.ERROR -> "Error de impresión"
    PrintStatus.CANCELLED -> "Impresión cancelada"
}

/** QR dibujado en pantalla con la misma matriz que se imprime. Siempre negro sobre blanco. */
@Composable
fun QrCode(payload: String, modifier: Modifier = Modifier) {
    val matrix = remember(payload) { QrMatrix.encode(payload) }
    Canvas(modifier = modifier.aspectRatio(1f)) {
        val cell = size.minDimension / matrix.size
        drawRect(Color.White)
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (matrix.isBlack(x, y)) {
                    drawRect(Color.Black, topLeft = Offset(x * cell, y * cell), size = Size(cell + 0.5f, cell + 0.5f))
                }
            }
        }
    }
}
