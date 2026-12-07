package com.estacionamiento.app.feature.active

import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.ActiveStay
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Filtro por modalidad de «Vehículos activos»: solo decide qué filas se ven. */
class ActiveFilterTest {
    private var nextId = 1L

    private fun stay(plate: String, code: String, tariff: TariffParams?, vehicleTypeName: String? = null) = ActiveStay(
        StayEntity(
            id = nextId++, publicCode = code, plate = plate, plateRaw = plate, entryAt = 0, exitAt = null,
            type = StayType.NORMAL, status = StayStatus.ACTIVE, tariffId = 1, tariffVersion = 1,
            tariffSnapshot = tariff?.let { TariffSnapshotCodec.encode(it) } ?: "basura",
            agreementId = null, agreementSnapshot = null, specialTicketId = null, totalMinor = null, paidMinor = 0,
            balanceMinor = null, chargeBreakdown = null, notes = null, printStatus = PrintStatus.PENDING,
            createdAt = 0, updatedAt = 0, vehicleTypeName = vehicleTypeName,
        ),
        fromEarlierShift = false,
    )

    private val general = stay("GENE11", "AAAAAAAA", ConfirmedDefaults.GENERAL)
    private val truck = stay("CAMI11", "BBBBBBBB", ConfirmedDefaults.TRUCK, vehicleTypeName = "Camión")
    private val daily = stay("DIAR11", "CCCCCCCC", ConfirmedDefaults.DAILY)
    private val daily2 = stay("DIAR22", "DDDDDDDD", ConfirmedDefaults.DAILY)
    // Anterior a la modalidad (sin `qm`), aunque el vehículo sea un camión.
    private val legacyTruck = stay("VIEJ11", "EEEEEEEE", ConfirmedDefaults.TRUCK.copy(quickMode = null), vehicleTypeName = "Camión")
    private val unreadable = stay("ROTA11", "FFFFFFFF", null)
    private val all = listOf(general, truck, daily, daily2, legacyTruck, unreadable)

    private fun plates(filter: ActiveFilter, query: String = "") = filterActive(all, filter, query).map { it.stay.plate }

    @Test
    fun allShowsEveryModeAndStaysWithoutOne() {
        assertEquals(all.map { it.stay.plate }, plates(ActiveFilter.ALL))
    }

    @Test
    fun truckShowsOnlyTruckMode() {
        assertEquals(listOf("CAMI11"), plates(ActiveFilter.TRUCK))
    }

    @Test
    fun dailyShowsOnlyDailyMode() {
        assertEquals(listOf("DIAR11", "DIAR22"), plates(ActiveFilter.DAILY))
    }

    @Test
    fun theVehicleTypeIsNotTheMode() {
        // Un camión registrado con una tarifa sin modalidad no se cuenta como modalidad Camión.
        assertNull(stayQuickMode(legacyTruck.stay.tariffSnapshot))
        assertEquals(TariffQuickMode.TRUCK, stayQuickMode(truck.stay.tariffSnapshot))
        assertNull(stayQuickMode(unreadable.stay.tariffSnapshot))
    }

    @Test
    fun switchingFiltersNeverChangesTheList() {
        val before = all.toList()
        for (f in listOf(ActiveFilter.TRUCK, ActiveFilter.DAILY, ActiveFilter.ALL)) filterActive(all, f, "")
        assertEquals(before, all)
        assertEquals(6, plates(ActiveFilter.ALL).size)
    }

    @Test
    fun searchAndFilterCombine() {
        assertEquals(listOf("DIAR22"), plates(ActiveFilter.DAILY, "diar-22"))
        assertEquals(emptyList<String>(), plates(ActiveFilter.TRUCK, "DIAR"))
        assertEquals(listOf("DIAR11", "DIAR22"), plates(ActiveFilter.ALL, "DIAR"))
        // El código del ticket también sirve para buscar.
        assertEquals(listOf("CAMI11"), plates(ActiveFilter.TRUCK, "BBBB"))
    }
}
