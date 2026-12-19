package com.estacionamiento.app

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.lifecycleScope
import com.estacionamiento.app.ui.AppRoot
import com.estacionamiento.app.ui.LocalAppContainer
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val container get() = (application as EstacionamientoApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // En el hilo principal: si el envío está activado, crea el cliente de Supabase y lo arranca.
        lifecycleScope.launch { runCatching { container.syncController.applySetting() } }
        // Quien tiene la caja abierta sigue identificado aunque se haya cerrado la app.
        lifecycleScope.launch { runCatching { container.resumeOpenShiftOperator() } }
        // Vehículos de los otros teléfonos (cada uno con su impresora y su operador).
        runCatching { container.startSharedStays() }
        setContent {
            CompositionLocalProvider(LocalAppContainer provides container) {
                EstacionamientoTheme { AppRoot() }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) container.backgroundSince = SystemClock.elapsedRealtime()
    }

    /**
     * Teléfono compartido: tras [LOCK_AFTER_MS] en segundo plano se vuelve a la selección de
     * perfil, salvo que quien está identificado tenga la caja abierta en este teléfono: con la
     * caja abierta no se pide el PIN. Al cerrar la caja sí se cierra la sesión.
     */
    override fun onStart() {
        super.onStart()
        val since = container.backgroundSince
        container.backgroundSince = 0L
        container.sharedStaysPoller.poke()
        val qa = container.quickAccess ?: return
        val user = qa.unlocked.value
        if (since > 0 && SystemClock.elapsedRealtime() - since > LOCK_AFTER_MS && user != null) {
            lifecycleScope.launch {
                if (runCatching { container.openShiftOperator() }.getOrNull() == user) return@launch
                runCatching { qa.lock("segundo_plano") }
            }
        }
    }

    companion object {
        const val LOCK_AFTER_MS = 2 * 60_000L
    }
}
