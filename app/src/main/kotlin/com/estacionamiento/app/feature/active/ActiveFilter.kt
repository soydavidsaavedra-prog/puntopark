package com.estacionamiento.app.feature.active

import com.estacionamiento.app.data.repository.ActiveStay
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.plate.Plate
import com.estacionamiento.domain.tariff.TariffSnapshotCodec

/** Filtro por modalidad de la lista de vehículos dentro. Solo cambia lo que se muestra. */
enum class ActiveFilter(val quickMode: TariffQuickMode?) {
    ALL(null),
    TRUCK(TariffQuickMode.TRUCK),
    DAILY(TariffQuickMode.DAILY),
}

/**
 * Modalidad con la que se cobra la estancia: la guardada en su instantánea de tarifa
 * (clave `qm`), la misma que decide el cobro y el icono de la fila. No se deduce del
 * tipo de vehículo. Las estancias anteriores a la modalidad, o con una tarifa sin
 * marcar, no tienen: solo aparecen en «Todos».
 */
internal fun stayQuickMode(tariffSnapshot: String): TariffQuickMode? =
    runCatching { TariffSnapshotCodec.decode(tariffSnapshot).quickMode }.getOrNull()

/** Aplica la modalidad y el texto de búsqueda (matrícula o código), sin tocar la lista original. */
internal fun filterActive(stays: List<ActiveStay>, filter: ActiveFilter, query: String): List<ActiveStay> {
    val q = Plate.normalize(query)
    return stays.filter { a ->
        (filter.quickMode == null || stayQuickMode(a.stay.tariffSnapshot) == filter.quickMode) &&
            (q.isEmpty() || q in a.stay.plate || q in a.stay.publicCode)
    }
}
