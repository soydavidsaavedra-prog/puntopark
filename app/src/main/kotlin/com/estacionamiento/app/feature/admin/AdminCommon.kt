package com.estacionamiento.app.feature.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/** Períodos que se pueden consultar en historial y reportes, siempre [desde, hasta). */
enum class Period(val label: String) {
    TODAY("Hoy"),
    YESTERDAY("Ayer"),
    LAST_7("Últimos 7 días"),
    THIS_MONTH("Este mes"),
    LAST_30("Últimos 30 días");

    fun range(now: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun start(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val tomorrow = start(today.plusDays(1))
        return when (this) {
            TODAY -> start(today) to tomorrow
            YESTERDAY -> start(today.minusDays(1)) to start(today)
            LAST_7 -> start(today.minusDays(6)) to tomorrow
            THIS_MONTH -> start(today.withDayOfMonth(1)) to tomorrow
            LAST_30 -> start(today.minusDays(29)) to tomorrow
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PeriodChips(selected: Period, onSelect: (Period) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Period.entries.forEach { p -> FilterChip(selected == p, { onSelect(p) }, label = { Text(p.label) }) }
    }
}

/** "12,5" → 1250 puntos básicos; null si no es un porcentaje válido con hasta 2 decimales. */
fun parsePercentBasisPoints(input: String): Long? = runCatching {
    BigDecimal(input.trim().replace(',', '.')).movePointRight(2).longValueExact()
}.getOrNull()

fun formatBasisPoints(bp: Long): String = BigDecimal.valueOf(bp, 2).stripTrailingZeros().toPlainString().replace('.', ',') + " %"

/** Número entero positivo o null si está vacío; [invalid] si no es un número. */
fun parseOptionalInt(input: String): Result<Int?> {
    val t = input.trim()
    if (t.isEmpty()) return Result.success(null)
    return t.toIntOrNull()?.let { Result.success(it) } ?: Result.failure(IllegalArgumentException())
}

/** Fin de vigencia a [days] días desde [from] (fin del día local), o null sin vencimiento. */
fun validUntil(from: Long, days: Int?, zone: ZoneId = ZoneId.systemDefault()): Long? = days?.let {
    java.time.Instant.ofEpochMilli(from).atZone(zone).toLocalDate().plusDays(it.toLong()).atStartOfDay(zone).toInstant().toEpochMilli() - 1
}
