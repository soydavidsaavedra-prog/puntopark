package com.estacionamiento.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.estacionamiento.domain.cliente.Cliente
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Identidad del cliente. Los dos colores de marca salen de `cliente/cliente.json`
 * (colores.primario y colores.oscuro, ver [Cliente]); el tono claro y los del modo
 * oscuro se calculan a partir de ellos. El resto son neutros y colores de estado.
 */
object Brand {
    val Blue = Color(Cliente.COLOR_PRIMARIO)
    val Navy = Color(Cliente.COLOR_OSCURO)
    val BlueTint = lerp(Blue, Color.White, 0.85f)
    /** Primario para el modo oscuro: el de marca aclarado, legible sobre fondo oscuro. */
    val BlueLight = lerp(Blue, Color.White, 0.65f)
    /** Contenedor del primario en modo oscuro. */
    val BlueDeep = lerp(Blue, Color(0xFF10141C), 0.35f)
    val Background = Color(0xFFF4F6FA)
    val SurfaceAlt = Color(0xFFEBEFF6)
    val Outline = Color(0xFFC3CAD8)
}

/** Espaciados y radios compartidos: usar estos valores en vez de números sueltos. */
object Dimens {
    val gap = 12.dp
    val gapSmall = 8.dp
    val screenPadding = 16.dp
    val cardPadding = 16.dp
    /** Altura mínima de los botones operativos principales (ingreso y salida). */
    val primaryActionHeight = 88.dp
    val actionHeight = 64.dp
    val fieldMinHeight = 56.dp

    // Rediseño compacto (plan B.4). Las pantallas pasan a estos valores una a una.
    val space4 = 4.dp
    val space8 = 8.dp
    val space12 = 12.dp
    val space16 = 16.dp
    /** Acción principal de una pantalla (registrar ingreso, cobrar). */
    val mainAction = 56.dp
    /** Acciones secundarias y selectores. */
    val secondaryAction = 48.dp
    /** Área táctil mínima de cualquier control. */
    val minTouch = 48.dp
    /** Indicador pequeño del inicio. */
    val kpiHeight = 72.dp
    val radiusMedium = 12.dp
    val radiusLarge = 16.dp
}

/** Colores de estado (dentro, pagado, pendiente, error...). Siempre se acompañan de texto o icono. */
@Immutable
data class StatusColors(
    val success: Color, val onSuccess: Color, val successContainer: Color, val onSuccessContainer: Color,
    val warning: Color, val warningContainer: Color, val onWarningContainer: Color,
    val info: Color, val infoContainer: Color, val onInfoContainer: Color,
    val neutralContainer: Color, val onNeutralContainer: Color,
)

private val LightStatus = StatusColors(
    success = Color(0xFF1F6B45), onSuccess = Color.White, successContainer = Color(0xFFD6EFE1), onSuccessContainer = Color(0xFF0B2E1C),
    warning = Color(0xFF8A5A00), warningContainer = Color(0xFFFCE8C3), onWarningContainer = Color(0xFF3A2600),
    info = Brand.Blue, infoContainer = Brand.BlueTint, onInfoContainer = Brand.Navy,
    neutralContainer = Brand.SurfaceAlt, onNeutralContainer = Color(0xFF3A4252),
)

private val DarkStatus = StatusColors(
    success = Color(0xFF8FD3AE), onSuccess = Color(0xFF0B2E1C), successContainer = Color(0xFF1C4A33), onSuccessContainer = Color(0xFFD6EFE1),
    warning = Color(0xFFF0C26A), warningContainer = Color(0xFF5A3D00), onWarningContainer = Color(0xFFFCE8C3),
    info = Brand.BlueLight, infoContainer = Brand.BlueDeep, onInfoContainer = Brand.BlueTint,
    neutralContainer = Color(0xFF2A303C), onNeutralContainer = Color(0xFFD5DAE4),
)

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

private val Light = lightColorScheme(
    primary = Brand.Blue,
    onPrimary = Color.White,
    primaryContainer = Brand.BlueTint,
    onPrimaryContainer = Brand.Navy,
    secondary = Brand.Navy,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE1E5EE),
    onSecondaryContainer = Brand.Navy,
    tertiary = Color(0xFF8A5A00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFCE8C3),
    onTertiaryContainer = Color(0xFF3A2600),
    background = Brand.Background,
    onBackground = Color(0xFF151A24),
    surface = Color.White,
    onSurface = Color(0xFF151A24),
    surfaceVariant = Brand.SurfaceAlt,
    onSurfaceVariant = Color(0xFF4A5263),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFF7F8FB),
    surfaceContainerHighest = Brand.SurfaceAlt,
    outline = Brand.Outline,
    outlineVariant = Color(0xFFE0E4EC),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
)

private val Dark = darkColorScheme(
    primary = Brand.BlueLight,
    onPrimary = Brand.Navy,
    primaryContainer = Brand.BlueDeep,
    onPrimaryContainer = Brand.BlueTint,
    secondary = Color(0xFFC3CAD8),
    onSecondary = Brand.Navy,
    secondaryContainer = Color(0xFF2E3647),
    onSecondaryContainer = Color(0xFFE1E5EE),
    tertiary = Color(0xFFF0C26A),
    onTertiary = Color(0xFF3A2600),
    tertiaryContainer = Color(0xFF5A3D00),
    onTertiaryContainer = Color(0xFFFCE8C3),
    background = Color(0xFF10141C),
    surface = Color(0xFF161B25),
    surfaceVariant = Color(0xFF2A303C),
    onSurfaceVariant = Color(0xFFC2C8D4),
    outline = Color(0xFF5C6577),
    outlineVariant = Color(0xFF353C4A),
)

/** Tipografía del sistema (sin fuentes descargadas) con jerarquía más marcada. */
private val AppTypography = Typography().let { t ->
    t.copy(
        headlineMedium = t.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
        headlineSmall = t.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = t.titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
        labelLarge = t.labelLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun EstacionamientoTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalStatusColors provides if (dark) DarkStatus else LightStatus) {
        MaterialTheme(
            colorScheme = if (dark) Dark else Light,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
