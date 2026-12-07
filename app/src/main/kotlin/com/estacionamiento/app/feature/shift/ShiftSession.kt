package com.estacionamiento.app.feature.shift

import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Paso del cierre de caja en que está el teléfono. Vive en el contenedor (no en una
 * pantalla) para que el cierre termine aunque la pantalla cambie al quedar sin turno,
 * y para mostrar el reporte justo después de cerrar.
 */
class ShiftSession(private val repo: ShiftRepository, private val scope: CoroutineScope) {
    sealed interface State {
        data object Idle : State
        /** Contando el efectivo: se muestra el resumen previo y el formulario. */
        data object Counting : State
        /** Guardando el cierre; no se acepta otro toque. */
        data object Closing : State
        /**
         * Mostrando el reporte de un cierre (recién hecho o elegido del historial).
         * [afterClose]: recién cerrado; al terminar se cierra la sesión operativa.
         */
        data class Reviewing(val shiftId: Long, val afterClose: Boolean = false) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun startClosing() {
        _error.value = null
        _state.compareAndSet(State.Idle, State.Counting)
    }

    fun cancelClosing() {
        _state.compareAndSet(State.Counting, State.Idle)
    }

    /** Cierra una sola vez: un segundo toque mientras se guarda no hace nada. */
    fun close(declared: Money?, note: String, cardMachine: Money? = null) {
        if (!_state.compareAndSet(State.Counting, State.Closing)) return
        scope.launch {
            when (val r = repo.closeShift(declared, note, cardMachine)) {
                is AppResult.Ok -> { _error.value = null; _state.value = State.Reviewing(r.value.id, afterClose = true) }
                is AppResult.Err -> { _error.value = r.error.message; _state.value = State.Counting }
            }
        }
    }

    fun review(shiftId: Long) {
        if (_state.value == State.Idle) _state.value = State.Reviewing(shiftId)
    }

    fun finishReview() {
        if (_state.value is State.Reviewing) _state.value = State.Idle
    }
}
