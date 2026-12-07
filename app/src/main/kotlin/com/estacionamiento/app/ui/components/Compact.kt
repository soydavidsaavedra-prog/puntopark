package com.estacionamiento.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.ui.theme.Dimens

/*
 * Componentes compactos del rediseño (plan B.4): pensados para 360×640 dp y texto
 * grande. Ninguno fija una altura máxima: con letra grande crecen en vez de cortar.
 * Solo presentación; no leen datos ni cambian el comportamiento de las pantallas.
 */

/** Indicador pequeño del inicio: etiqueta arriba y valor. [value] null = cargando. */
@Composable
fun KpiChip(label: String, value: String?, icon: ImageVector, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    AppCard(modifier = modifier.heightIn(min = Dimens.kpiHeight), onClick = onClick, contentPadding = Dimens.space12) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.space4)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Sin límite de líneas: con letra grande el valor baja de línea, nunca se corta.
        Text(value ?: "…", style = MaterialTheme.typography.titleLarge)
    }
}

/** Una opción de [ChoiceSelector]. [enabled] false la muestra pero no se puede elegir. */
data class ChoiceOption<T>(val value: T, val label: String, val icon: ImageVector? = null, val enabled: Boolean = true)

/**
 * Selector de una opción entre pocas (modalidad, método de pago). La elegida va
 * rellena y con ✓, así no depende solo del color. Hasta [perRow] opciones por fila;
 * con más, sigue en filas nuevas en vez de achicar el texto.
 */
@Composable
fun <T> ChoiceSelector(
    options: List<ChoiceOption<T>>,
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    perRow: Int = 3,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimens.space8)) {
        options.chunked(perRow.coerceAtLeast(1)).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                row.forEach { o -> ChoiceButton(o, o.value == selected, { onSelect(o.value) }) }
                // Las filas incompletas conservan el ancho de cada opción.
                repeat(perRow - row.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun <T> RowScope.ChoiceButton(o: ChoiceOption<T>, isSelected: Boolean, onClick: () -> Unit) {
    val m = Modifier.weight(1f).heightIn(min = Dimens.secondaryAction).semantics {
        selected = isSelected
        role = Role.RadioButton
    }
    val padding = PaddingValues(horizontal = Dimens.space8, vertical = Dimens.space4)
    val content: @Composable RowScope.() -> Unit = {
        val icon = if (isSelected) Icons.Filled.Check else o.icon
        icon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp)) }
        Text(
            o.label, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = if (icon != null) Dimens.space4 else 0.dp),
        )
    }
    val shape = RoundedCornerShape(Dimens.radiusMedium)
    if (isSelected) Button(onClick = onClick, enabled = o.enabled, modifier = m, shape = shape, contentPadding = padding, content = content)
    else OutlinedButton(onClick = onClick, enabled = o.enabled, modifier = m, shape = shape, contentPadding = padding, content = content)
}

/** Botón de la acción principal de una pantalla, de [Dimens.mainAction] como mínimo. */
@Composable
fun MainActionButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    Button(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(Dimens.radiusLarge),
        modifier = modifier.fillMaxWidth().heightIn(min = Dimens.mainAction),
    ) {
        icon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(22.dp)) }
        Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = if (icon != null) Dimens.space8 else 0.dp))
    }
}

/** Acceso rápido con icono y texto, de [Dimens.secondaryAction] como mínimo. */
@Composable
fun QuickAction(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick, shape = RoundedCornerShape(Dimens.radiusMedium),
        contentPadding = PaddingValues(horizontal = Dimens.space8, vertical = Dimens.space8),
        modifier = modifier.heightIn(min = Dimens.secondaryAction),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
    }
}

/**
 * Fila compacta de un vehículo: patente, modalidad, tiempo e importe. [badges] para
 * estados extra (impresión pendiente, turno anterior), siempre con texto.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StayRow(
    plate: String,
    elapsed: String,
    amount: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    modeIcon: ImageVector? = null,
    modeLabel: String? = null,
    badges: @Composable () -> Unit = {},
) {
    AppCard(modifier = modifier, onClick = onClick, contentPadding = Dimens.space12) {
        // Patente e importe arriba; tarifa y tiempo en líneas propias de ancho completo,
        // para que con letra grande ninguna columna quede sin espacio.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.space12)) {
            PlateDisplay(plate, large = false)
            Text(
                amount, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.End, modifier = Modifier.weight(1f),
            )
        }
        if (modeIcon != null || modeLabel != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.space4)) {
                modeIcon?.let { Icon(it, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp)) }
                modeLabel?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        Text(elapsed, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // En varias líneas si no caben: con texto grande no se corta ninguna.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.space8), verticalArrangement = Arrangement.spacedBy(Dimens.space4)) { badges() }
    }
}

/** Grupo del menú con su título. */
@Composable
fun MenuSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    SectionTitle(title)
    AppCard(contentPadding = 0.dp) { Column(content = content) }
}

/** Entrada del menú: icono, texto y nota opcional; ocupa al menos [Dimens.minTouch]. */
@Composable
fun MenuItem(label: String, icon: ImageVector, onClick: () -> Unit, note: String? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Dimens.minTouch).clickable(onClick = onClick)
            .padding(horizontal = Dimens.space16, vertical = Dimens.space8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.space12),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

enum class SetupStepState(val label: String) { PENDING("Pendiente"), DONE("Listo"), SKIPPED("Omitido") }

/** Paso de la configuración inicial: número, título, estado con texto y su contenido. */
@Composable
fun SetupStep(number: Int, title: String, state: SetupStepState, content: @Composable ColumnScope.() -> Unit) {
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.space12)) {
            Box(
                // Mínimo 32 dp: con letra grande el círculo crece en vez de cortar el número.
                Modifier.sizeIn(minWidth = 32.dp, minHeight = 32.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(number.toString(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            StatusChip(
                when (state) {
                    SetupStepState.DONE -> StatusKind.PAID
                    SetupStepState.SKIPPED -> StatusKind.CLOSED
                    SetupStepState.PENDING -> StatusKind.PENDING
                },
                state.label,
            )
        }
        content()
    }
}

/**
 * Encabezado compacto del inicio: isologo, nombre del negocio, quién opera y, a la
 * derecha, los estados (conexión, envío) que pase [status].
 */
@Composable
fun AppTopBar(title: String, subtitle: String?, modifier: Modifier = Modifier, status: @Composable RowScope.() -> Unit = {}) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = Dimens.space16, vertical = Dimens.space8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.space12),
        ) {
            BrandMark(size = 32.dp)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                subtitle?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space4), verticalAlignment = Alignment.CenterVertically, content = status)
        }
    }
}
