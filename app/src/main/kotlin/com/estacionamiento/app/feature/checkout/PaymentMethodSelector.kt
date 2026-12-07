package com.estacionamiento.app.feature.checkout

import androidx.compose.runtime.Composable
import com.estacionamiento.app.data.db.PaymentMethodEntity
import com.estacionamiento.app.ui.components.ChoiceOption
import com.estacionamiento.app.ui.components.ChoiceSelector
import com.estacionamiento.app.ui.theme.AppIcons
import com.estacionamiento.domain.model.PaymentMethodKind

/** Texto de cada método; el que no está clasificado lo dice, porque no suma al efectivo esperado. */
internal fun PaymentMethodEntity.choiceLabel() =
    if (kind == PaymentMethodKind.UNSPECIFIED) "$name (sin clasificar)" else name

/**
 * Métodos de pago como botones segmentados (plan B.4): uno por método, el elegido
 * relleno y con ✓. No elige ninguno por su cuenta: el cobro espera a que se toque uno.
 */
@Composable
internal fun PaymentMethodSelector(methods: List<PaymentMethodEntity>, selectedId: Long?, onSelect: (Long) -> Unit) {
    ChoiceSelector(
        options = methods.map { m -> ChoiceOption(m.id, m.choiceLabel(), if (m.kind == PaymentMethodKind.CASH) AppIcons.Cash else null) },
        selected = selectedId,
        onSelect = onSelect,
        perRow = 2,
    )
}
