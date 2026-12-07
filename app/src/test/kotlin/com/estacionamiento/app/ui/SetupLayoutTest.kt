package com.estacionamiento.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.estacionamiento.app.feature.setup.PrinterSetup
import com.estacionamiento.app.feature.setup.ServerStatus
import com.estacionamiento.app.feature.setup.SetupActions
import com.estacionamiento.app.feature.setup.SetupContent
import com.estacionamiento.app.feature.setup.SetupState
import com.estacionamiento.app.feature.setup.serverText
import com.estacionamiento.app.printer.LinkState
import com.estacionamiento.app.printer.PairedDevice
import com.estacionamiento.app.ui.components.SetupStepState
import com.estacionamiento.app.ui.navigation.Destination
import com.estacionamiento.app.ui.theme.EstacionamientoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Configuración inicial en 360×640 dp: 328 dp útiles de ancho. */
// Gráficos nativos: el modo por defecto de Robolectric no mide el texto de verdad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi")
class SetupLayoutTest {
    @get:Rule val rule = createComposeRule()

    private val mptii = PairedDevice("MPT-II", "00:11:22:33:44:55", looksLikeMptii = true)
    private val other = PairedDevice("Auriculares PRUEBA", "66:77:88:99:AA:BB", looksLikeMptii = false)

    private val pending = SetupState(
        camera = SetupStepState.PENDING,
        printer = PrinterSetup(paired = listOf(mptii, other)),
        server = ServerStatus.NotConfigured,
        tariffs = SetupStepState.DONE,
        canTariffs = false,
    )

    private fun show(state: SetupState = pending, actions: SetupActions = SetupActions()) = rule.setContent {
        EstacionamientoTheme {
            Column(Modifier.size(328.dp, 488.dp).verticalScroll(rememberScrollState())) { SetupContent(state, actions) }
        }
    }

    private fun count(text: String, substring: Boolean = false) =
        rule.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().size

    private fun option(label: String) = rule.onNode(hasText(label) and isSelectable())

    private fun assertNoTextIsCut() {
        val hasLayout = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        rule.onAllNodes(hasLayout, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results.forEach {
                // Cortado = líneas que no caben, «…» o una línea más ancha que su caja
                // (con 2 px de tolerancia por el espaciado entre letras).
                val widest = (0 until it.lineCount).maxOfOrNull { l -> it.getLineRight(l) - it.getLineLeft(l) } ?: 0f
                val cut = it.didOverflowHeight ||
                    (0 until it.lineCount).any { l -> it.isLineEllipsized(l) } ||
                    widest - it.size.width > 2f
                assertFalse(
                    "Texto cortado: ${it.layoutInput.text} (caja ${it.size}, líneas ${it.lineCount}, línea más ancha $widest, alto ${it.didOverflowHeight}, máx. ${it.layoutInput.constraints})",
                    cut,
                )
            }
        }
    }

    @Test
    fun stepsLeadToTheirScreens() {
        var camera = false
        val opened = mutableListOf<Destination>()
        show(actions = SetupActions(onCamera = { camera = true }, onNavigate = { opened += it }))
        rule.onNodeWithText("Permitir la cámara").performScrollTo().performClick()
        rule.onNodeWithText("Conectar y probar en «Tickets e impresora»").performScrollTo().performClick()
        rule.onNodeWithText("Abrir «Cuenta»").performScrollTo().performClick()
        assertTrue(camera)
        assertEquals(listOf(Destination.PRINTER, Destination.ACCOUNT), opened)
        // Sin permiso de configuración no se ofrece abrir «Tarifas».
        assertEquals(0, count("Abrir «Tarifas»"))
        assertNoTextIsCut()
    }

    @Test
    fun cameraButtonHiddenOnceGranted() {
        show(pending.copy(camera = SetupStepState.DONE))
        assertEquals(0, count("Permitir la cámara"))
    }

    @Test
    fun withoutBluetoothPermissionItAsksForNearbyDevices() {
        var asked = false
        show(pending.copy(printer = PrinterSetup(hasPermission = false)), SetupActions(onRequestBluetooth = { asked = true }))
        rule.onNodeWithText("Permitir «Dispositivos cercanos»").performScrollTo().performClick()
        assertTrue(asked)
        // Sin permiso no se listan equipos ni se ofrece el ajuste del sistema todavía.
        assertEquals(0, count("Abrir los ajustes de la app"))
        assertEquals(0, count("Actualizar lista"))
    }

    @Test
    fun deniedPermissionExplainsHowToContinueWithoutBlocking() {
        var settings = false
        var finished = false
        var camera = false
        show(
            pending.copy(printer = PrinterSetup(hasPermission = false, permissionDenied = true)),
            SetupActions(onOpenAppSettings = { settings = true }, onFinish = { finished = true }, onCamera = { camera = true }),
        )
        rule.onNodeWithText("Sin el permiso «Dispositivos cercanos» no se puede imprimir", substring = true).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Abrir los ajustes de la app").performScrollTo().performClick()
        assertTrue(settings)
        // Se puede volver a pedir y el resto de la guía sigue funcionando.
        rule.onNodeWithText("Permitir «Dispositivos cercanos»").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Permitir la cámara").performScrollTo().performClick()
        rule.onNodeWithText("Terminar configuración").performScrollTo().performClick()
        assertTrue(camera)
        assertTrue(finished)
        assertNoTextIsCut()
    }

    @Test
    fun pairedPrinterIsMarkedAndSelectable() {
        val chosen = mutableListOf<PairedDevice>()
        show(actions = SetupActions(onSelectPrinter = { chosen += it }))
        option("★ MPT-II").performScrollTo().performClick()
        option("Auriculares PRUEBA").performScrollTo().performClick()
        assertEquals(listOf(mptii, other), chosen)
    }

    @Test
    fun chosenButNotConnectedIsNotClaimedAsReady() {
        show(pending.copy(printer = PrinterSetup(paired = listOf(mptii), selectedAddress = mptii.address)))
        rule.onNodeWithText("Impresora elegida, todavía sin comprobar", substring = true).performScrollTo().assertIsDisplayed()
        // Solo la cámara, la impresora y el servidor están pendientes; las tarifas ya están.
        assertEquals(3, count("Pendiente"))
    }

    @Test
    fun onlyARealConnectionMarksThePrinterReady() {
        show(
            pending.copy(
                camera = SetupStepState.DONE,
                printer = PrinterSetup(paired = listOf(mptii), selectedAddress = mptii.address, link = LinkState.Connected("MPT-II")),
                server = ServerStatus.Reachable,
            )
        )
        assertEquals(0, count("Pendiente"))
        assertEquals(0, count("todavía sin comprobar", substring = true))
        rule.onNodeWithText("Imprime la página de prueba para confirmar el papel", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun eachServerStateIsShownAndOnlyReachableIsReady() {
        val states = listOf(
            ServerStatus.NotConfigured, ServerStatus.Checking, ServerStatus.Reachable, ServerStatus.Offline,
            ServerStatus.Misconfigured(401), ServerStatus.ServerError(503),
        )
        var current by mutableStateOf<ServerStatus>(ServerStatus.NotConfigured)
        var rechecks = 0
        rule.setContent {
            EstacionamientoTheme {
                Column(Modifier.size(328.dp, 488.dp).verticalScroll(rememberScrollState())) {
                    SetupContent(
                        pending.copy(camera = SetupStepState.DONE, printer = PrinterSetup(link = LinkState.Connected("MPT-II")), server = current),
                        SetupActions(onCheckServer = { rechecks++ }),
                    )
                }
            }
        }
        for (s in states) {
            current = s
            rule.waitForIdle()
            rule.onNodeWithText(serverText(s)).performScrollTo().assertIsDisplayed()
            assertEquals(s.toString(), if (s == ServerStatus.Reachable) 0 else 1, count("Pendiente"))
            // Sin dirección del servidor no hay nada que volver a comprobar.
            assertEquals(s.toString(), if (s == ServerStatus.NotConfigured) 0 else 1, count("Comprobar de nuevo") + count("Comprobando…"))
        }
        rule.onNodeWithText("Comprobar de nuevo").performScrollTo().performClick()
        assertEquals(1, rechecks)
        assertTrue(serverText(ServerStatus.Misconfigured(401)).contains("401"))
        assertTrue(serverText(ServerStatus.Offline).contains("se enviará cuando vuelva la red"))
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
    fun largerTextDoesNotCut() {
        show(pending.copy(printer = PrinterSetup(hasPermission = false, permissionDenied = true), server = ServerStatus.Misconfigured(401)))
        assertNoTextIsCut()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2.0f)
    fun hugeTextScrollsInsteadOfCutting() {
        show(pending.copy(printer = PrinterSetup(paired = listOf(mptii, other), selectedAddress = mptii.address), server = ServerStatus.Offline))
        assertNoTextIsCut()
        for (label in listOf("Cámara", "Impresora MPT-II", "Servidor", "Tarifas", "Hay tarifas activas.", "Terminar configuración")) {
            rule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
    }
}
