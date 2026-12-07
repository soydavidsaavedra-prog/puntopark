package com.estacionamiento.app.feature.pending

import androidx.compose.runtime.Composable
import com.estacionamiento.app.ui.components.Banner
import com.estacionamiento.app.ui.components.BannerKind
import com.estacionamiento.app.ui.components.ScreenScaffold

/** Pantalla honesta para funciones aún no implementadas: no simula datos. */
@Composable
fun PendingFeatureScreen(title: String, phase: Int, onBack: () -> Unit) {
    ScreenScaffold(title = title, onBack = onBack) {
        Banner(
            "No disponible todavía. Esta función se implementará en la Fase $phase del proyecto. Esta versión no registra " +
                "ni muestra datos de esta sección.",
            BannerKind.INFO,
        )
    }
}
