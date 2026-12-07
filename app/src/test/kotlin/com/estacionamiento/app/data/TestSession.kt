package com.estacionamiento.app.data

import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.ShiftStatus

/**
 * Sesión y caja de PRUEBA para las pruebas de Room. Simula lo que deja una cuenta
 * verificada por el servidor (no hay red ni datos reales) y una caja abierta.
 */
object TestSession {
    const val OWNER = "e0000000-0000-4000-8000-0000000000a1"
    const val OWNER_NAME = "Dueño PRUEBA"

    suspend fun signIn(
        db: AppDatabase, time: TimeSource,
        userId: String = OWNER, name: String = OWNER_NAME, role: StaffRole = StaffRole.OWNER,
    ) = OperatorRepository(db, time).setVerified(userId, name, role)

    /**
     * Inicia sesión y deja una caja abierta a su nombre. La caja se inserta directo (sin
     * encolar SHIFT_OPENED) para no cambiar lo que cada prueba cuenta en la cola.
     */
    suspend fun signInWithOpenShift(
        db: AppDatabase, time: TimeSource,
        userId: String = OWNER, name: String = OWNER_NAME, role: StaffRole = StaffRole.OWNER,
    ): ShiftEntity {
        signIn(db, time, userId, name, role)
        val s = ShiftEntity(
            uuid = Uuids.random(), deviceId = "prueba", status = ShiftStatus.OPEN, openedAt = time.nowMillis(),
            openingFloatMinor = 0, closedAt = null, expectedCashMinor = null, declaredCashMinor = null,
            differenceMinor = null, closeNote = null, userRef = userId, openedByName = name,
        )
        return s.copy(id = db.shiftDao().insert(s))
    }

    /**
     * Cambio de turno de PRUEBA: cierra (sin reporte) la caja abierta, si hay, e inicia
     * sesión con otra cuenta con su propia caja.
     */
    suspend fun handOver(db: AppDatabase, time: TimeSource, userId: String, name: String, role: StaffRole): ShiftEntity {
        closeFixtureShift(db, time)
        return signInWithOpenShift(db, time, userId, name, role)
    }

    /** Cierra sin reporte la caja de PRUEBA abierta, para probar la apertura real. */
    suspend fun closeFixtureShift(db: AppDatabase, time: TimeSource) {
        db.shiftDao().open()?.let { db.shiftDao().closeIfOpen(it.id, time.nowMillis(), 0, 0, 0, null, it.userRef, null, "") }
    }
}
