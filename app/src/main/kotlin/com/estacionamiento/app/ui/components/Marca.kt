package com.estacionamiento.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.estacionamiento.app.R
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.ui.theme.Dimens
import com.estacionamiento.app.ui.theme.LocalStatusColors

/*
 * Componentes visuales compartidos de la app. Solo presentación: no leen
 * datos ni cambian el comportamiento de las pantallas que los usan.
 */

/**
 * Logo del cliente (`cliente/logo.png`, copiado por tools/cliente/aplicar.py), sin
 * deformar. Va siempre sobre blanco: un logo con partes transparentes cambiaría
 * de apariencia sobre un fondo oscuro.
 */
@Composable
fun BrandLogo(modifier: Modifier = Modifier, maxWidth: Dp = 220.dp) {
    Surface(color = Color.White, shape = MaterialTheme.shapes.large, modifier = modifier) {
        Image(
            painter = painterResource(R.drawable.logo_marca),
            contentDescription = Branding.NAME,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp).widthIn(max = maxWidth).fillMaxWidth(),
        )
    }
}

/** Isologo del cliente (`cliente/isologo.png`) para encabezados compactos. Sobre blanco, por el mismo motivo que [BrandLogo]. */
@Composable
fun BrandMark(size: Dp = 40.dp) {
    Surface(color = Color.White, shape = MaterialTheme.shapes.small) {
        Image(
            painter = painterResource(R.drawable.isologo_marca),
            contentDescription = Branding.NAME,
            modifier = Modifier.padding(4.dp).size(size),
        )
    }
}

/** Tarjeta neutra con borde fino y sin sombra: el contenedor estándar de la app. */
@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentPadding: Dp = Dimens.cardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    val inner: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.padding(contentPadding), verticalArrangement = Arrangement.spacedBy(Dimens.gapSmall), content = content)
    }
    if (onClick != null) {
        OutlinedCard(onClick = onClick, modifier = modifier.fillMaxWidth(), colors = colors, border = border, content = inner)
    } else {
        OutlinedCard(modifier = modifier.fillMaxWidth(), colors = colors, border = border, content = inner)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(top = Dimens.gapSmall),
    )
}

/** Contador del panel: etiqueta, icono discreto y valor grande. [value] null = cargando. */
@Composable
fun StatTile(label: String, value: String?, icon: ImageVector, modifier: Modifier = Modifier, hint: String? = null) {
    AppCard(modifier = modifier, contentPadding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier.size(32.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
        Text(
            value ?: "…",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Botón operativo grande (ingreso, salida, cobro). Nunca más bajo que [Dimens.primaryActionHeight]. */
@Composable
fun PrimaryActionButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    secondary: Boolean = false,
    height: Dp = Dimens.primaryActionHeight,
    subtitle: String? = null,
) {
    val colors = if (secondary) {
        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary, contentColor = MaterialTheme.colorScheme.onSecondary)
    } else {
        ButtonDefaults.buttonColors()
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = colors,
        shape = MaterialTheme.shapes.large,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = height),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(30.dp))
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleLarge)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Acceso secundario del panel (administración): icono + texto, área táctil amplia. */
@Composable
fun SecondaryActionTile(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier, note: String? = null) {
    AppCard(modifier = modifier.heightIn(min = 96.dp), onClick = onClick, contentPadding = 14.dp) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
        Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Estados con significado propio. Cada uno se muestra con texto e icono, nunca solo con color. */
enum class StatusKind(val label: String) {
    INSIDE("Dentro"),
    PENDING("Pendiente"),
    PAID("Pagado"),
    CLOSED("Cerrado"),
    VOIDED("Anulado"),
    OFFLINE("Sin conexión"),
    ONLINE("Con conexión"),
    SYNC_PENDING("Sincronización pendiente"),
    SYNCED("Sincronizado"),
    PRINT_ERROR("Error de impresión"),
    INFO(""),
}

private enum class Tone { SUCCESS, WARNING, ERROR, INFO, NEUTRAL }

private fun StatusKind.tone() = when (this) {
    StatusKind.INSIDE, StatusKind.INFO -> Tone.INFO
    StatusKind.PAID, StatusKind.ONLINE, StatusKind.SYNCED -> Tone.SUCCESS
    StatusKind.PENDING, StatusKind.SYNC_PENDING, StatusKind.OFFLINE -> Tone.WARNING
    StatusKind.VOIDED, StatusKind.PRINT_ERROR -> Tone.ERROR
    StatusKind.CLOSED -> Tone.NEUTRAL
}

private fun Tone.icon(): ImageVector = when (this) {
    Tone.SUCCESS -> Icons.Filled.CheckCircle
    Tone.WARNING, Tone.ERROR -> Icons.Filled.Warning
    Tone.INFO, Tone.NEUTRAL -> Icons.Filled.Info
}

@Composable
private fun Tone.colors(): Pair<Color, Color> {
    val s = LocalStatusColors.current
    val c = MaterialTheme.colorScheme
    return when (this) {
        Tone.SUCCESS -> s.successContainer to s.onSuccessContainer
        Tone.WARNING -> s.warningContainer to s.onWarningContainer
        Tone.ERROR -> c.errorContainer to c.onErrorContainer
        Tone.INFO -> s.infoContainer to s.onInfoContainer
        Tone.NEUTRAL -> s.neutralContainer to s.onNeutralContainer
    }
}

/** Etiqueta de estado compacta. [text] reemplaza la etiqueta por defecto cuando hace falta más detalle. */
@Composable
fun StatusChip(kind: StatusKind, text: String? = null, modifier: Modifier = Modifier) {
    val tone = kind.tone()
    val (bg, fg) = tone.colors()
    Row(
        modifier = modifier.clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(tone.icon(), contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        // Con letra grande ocupa más líneas en vez de cortar el texto.
        Text(text ?: kind.label, style = MaterialTheme.typography.labelMedium, color = fg)
    }
}

enum class BannerKind { INFO, SUCCESS, WARNING, ERROR }

/** Mensaje destacado con icono: avisos, confirmaciones y errores. */
@Composable
fun Banner(text: String, kind: BannerKind = BannerKind.INFO, modifier: Modifier = Modifier) {
    val tone = when (kind) {
        BannerKind.INFO -> Tone.INFO
        BannerKind.SUCCESS -> Tone.SUCCESS
        BannerKind.WARNING -> Tone.WARNING
        BannerKind.ERROR -> Tone.ERROR
    }
    val (bg, fg) = tone.colors()
    Card(colors = CardDefaults.cardColors(containerColor = bg, contentColor = fg), shape = MaterialTheme.shapes.medium, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(tone.icon(), contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Matrícula destacada, con aspecto de placa: borde fino y letra monoespaciada. */
@Composable
fun PlateDisplay(plate: String, modifier: Modifier = Modifier, large: Boolean = true) {
    Box(
        modifier
            .clip(MaterialTheme.shapes.small)
            .background(Color.White)
            .border(2.dp, Color(0xFF151A24), MaterialTheme.shapes.small)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(
            plate.ifEmpty { "—" },
            style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF151A24),
            letterSpacing = 2.sp,
            maxLines = 1,
        )
    }
}

/** Importe principal (total a cobrar o estimado), fácil de ubicar. */
@Composable
fun AmountHighlight(label: String, amount: String, modifier: Modifier = Modifier, note: String? = null) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
            Text(
                amount,
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer) }
        }
    }
}

/** Fila de desglose: cada línea de [ChargeBreakdown] con la línea TOTAL resaltada. */
@Composable
fun BreakdownLines(lines: List<String>) {
    lines.forEach { line ->
        val isTotal = line.startsWith("TOTAL")
        val label = line.substringBefore(": ", line)
        val value = line.substringAfter(": ", "")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                label,
                style = if (isTotal) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                color = if (isTotal) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (value.isNotEmpty()) {
                Text(
                    value,
                    style = if (isTotal) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isTotal) FontWeight.Bold else null,
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

/** Contenedor de acciones apilado, con separación suficiente para evitar toques accidentales. */
@Composable
fun ActionColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimens.gap), content = content)
}
