package com.estacionamiento.app.data.repository

import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.core.Money
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * Cifras del panel principal. Las operativas son del turno abierto, nunca del día ni del
 * turno anterior: [collectedInShift] suma solo los pagos confirmados que recibió este turno,
 * y entradas y salidas son las registradas en él. [activeVehicles] cuenta todos los
 * vehículos que siguen dentro, aunque hayan entrado en un turno anterior
 * ([fromEarlierShifts] de ellos).
 */
data class DashboardStats(
    val activeVehicles: Int,
    val fromEarlierShifts: Int,
    val entriesInShift: Int,
    val exitsInShift: Int,
    val collectedInShift: Money,
    val activeTariffs: Int,
    val pendingPrintJobs: Int,
    /** Hay una caja abierta en este teléfono. */
    val shiftOpen: Boolean = false,
)

class DashboardRepository(
    private val db: AppDatabase,
    /** Anulaciones en curso (uuid de estancia): no cuentan como vehículos dentro. */
    private val paused: Flow<Map<String, Long>> = flowOf(emptyMap()),
) {

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(): Flow<DashboardStats> = db.shiftDao().observeOpen().flatMapLatest { open ->
        // Sin caja abierta no hay cifras de turno: cero, nunca las del turno anterior.
        val shift = open?.uuid
        val stays = db.stayDao()
        val counts = combine(
            stays.observeActive(),
            paused,
            shift?.let { stays.observeEntriesInShift(it) } ?: flowOf(0),
            shift?.let { stays.observeExitsInShift(it) } ?: flowOf(0),
        ) { all, pausedIds, entries, exits ->
            val inside = all.filter { it.uuid !in pausedIds }
            // Sin caja abierta, todas cuentan como de un turno anterior (igual que antes).
            val earlier = if (shift == null) inside.size else inside.count { it.entryShiftRef == null || it.entryShiftRef != shift }
            listOf(inside.size, earlier, entries, exits)
        }
        combine(
            counts,
            shift?.let { db.paymentDao().observeCollectedInShift(it) } ?: flowOf(0L),
            db.tariffDao().observeActiveCount(),
            db.printJobDao().observePending(),
        ) { c, collected, tariffs, pendingJobs ->
            DashboardStats(c[0], c[1], c[2], c[3], Money(collected), tariffs, pendingJobs.size, shiftOpen = shift != null)
        }
    }
}
