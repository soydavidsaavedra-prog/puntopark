package com.estacionamiento.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.app.account.AccountConfig
import com.estacionamiento.app.account.AccountRepository
import com.estacionamiento.app.account.ConfigGateway
import com.estacionamiento.app.account.TeamRepository
import com.estacionamiento.app.account.SupabaseAccountGateway
import com.estacionamiento.app.account.quick.FileVaultStorage
import com.estacionamiento.app.account.quick.KeystoreCipher
import com.estacionamiento.app.account.quick.QuickAccess
import com.estacionamiento.domain.quickaccess.ProfileVault
import io.github.jan.supabase.auth.SettingsSessionManager
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.SyncOperationEntity
import com.estacionamiento.app.data.repository.AgreementRepository
import com.estacionamiento.app.data.repository.BackupRepository
import com.estacionamiento.app.data.repository.ConfigRepository
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.repository.operatorRef
import com.estacionamiento.app.data.repository.unlockMethod
import com.estacionamiento.app.data.repository.RestoreRepository
import com.estacionamiento.app.data.repository.DashboardRepository
import com.estacionamiento.app.data.repository.ReportRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.SpecialTicketRepository
import com.estacionamiento.app.data.repository.VehicleTypeRepository
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.AuthorReach
import com.estacionamiento.app.data.sync.AuthorUnsent
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SharedStays
import com.estacionamiento.app.data.sync.SharedStaysPoller
import com.estacionamiento.app.data.sync.SharedStaysReport
import com.estacionamiento.app.data.sync.SyncController
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.app.data.sync.SyncTrigger
import com.estacionamiento.app.data.sync.WorkManagerBackgroundSync
import com.estacionamiento.app.feature.account.ConfigDownload
import com.estacionamiento.app.printer.BluetoothAccess
import com.estacionamiento.app.printer.PrintService
import com.estacionamiento.app.printer.PrinterSession
import com.estacionamiento.app.printer.TechLog
import com.estacionamiento.app.printer.asPort
import com.estacionamiento.core.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Inyección de dependencias manual. Con un único operador y pocos componentes,
 * un contenedor explícito es más simple de seguir que un framework de DI.
 */
class AppContainer(context: Context, val time: TimeSource = TimeSource.SYSTEM) {
    /** Ámbito de la aplicación: la conexión con la impresora sobrevive a los cambios de pantalla. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val database: AppDatabase = AppDatabase.build(context.applicationContext)
    val settingsRepository = SettingsRepository(database, time)
    val dashboardRepository by lazy { DashboardRepository(database, stayRepository.pausedSince) }
    val tariffRepository = TariffRepository(database, time)
    val paymentMethodRepository = PaymentMethodRepository(database, time)
    val defaultsRepository = com.estacionamiento.app.data.repository.DefaultsRepository(database, time, tariffRepository, paymentMethodRepository)
    /** Cola local de operaciones; [syncController] la envía al servidor cuando se activa. */
    val syncOutbox = SyncOutbox(database, time)
    /** Anulaciones pedidas en otros teléfonos: esas estancias quedan en pausa aquí también. */
    val pausedStays = com.estacionamiento.app.data.repository.PausedStays()
    val stayRepository = StayRepository(database, time, syncOutbox, pausedStays.remote)
    /** Solicitudes de autorización (anular, corregir matrícula, anular pago); se aplican solo autorizadas. */
    val authorizationRepository = com.estacionamiento.app.data.repository.AuthorizationRepository(database, time, stayRepository, syncOutbox)
    val vehicleTypeRepository = VehicleTypeRepository(database, time)
    val agreementRepository = AgreementRepository(database, time)
    val specialTicketRepository = SpecialTicketRepository(database, time, syncOutbox)
    val shiftRepository = ShiftRepository(database, time, syncOutbox, reviews = { ids -> syncController.reviews(ids) })
    val shiftSession = com.estacionamiento.app.feature.shift.ShiftSession(shiftRepository, appScope)
    val reportRepository = ReportRepository(database, time)
    val backupRepository = BackupRepository(database, context.applicationContext.getDatabasePath(AppDatabase.NAME), time)
    /** Restaurar una copia: revisa, pide confirmación y reemplaza la base (luego la app se reinicia). */
    val restoreRepository = RestoreRepository(
        database,
        context.applicationContext.getDatabasePath(AppDatabase.NAME),
        File(context.applicationContext.filesDir, "restauracion"),
        backupRepository,
        time,
    )
    /** Quién opera el teléfono (cuenta verificada por el servidor) y qué puede hacer. */
    val operatorRepository = OperatorRepository(database, time)
    /** Aplica la configuración descargada del servidor (tarifas y métodos de pago). */
    val configRepository = ConfigRepository(database, time)

    val techLog = TechLog()
    val bluetooth = BluetoothAccess(context.applicationContext)
    val printerSession = PrinterSession(
        factory = bluetooth.factory { settingsRepository.current().printerAddress },
        scope = appScope,
        log = techLog::add,
    )
    val printService = PrintService(database, time, settingsRepository, printerSession.asPort(), techLog::add)

    /** Configuración del servidor inyectada al compilar; null si esta versión no la trae. */
    val accountConfig: AccountConfig? = AccountConfig.from(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_PUBLISHABLE_KEY)

    /**
     * Cuenta en la nube (fase 5). Se crea recién al abrir la pantalla de cuenta, en el
     * hilo principal: al iniciar la app no hay ninguna conexión ni actividad de red
     * (salvo que el envío de la cola esté activado).
     */
    val accountRepository: AccountRepository? by lazy {
        accountGateway?.let { AccountRepository(it) }
    }

    /** Equipo (perfiles en el servidor). Solo el dueño puede cambiarlo; lo decide RLS. */
    val teamRepository: TeamRepository? by lazy { accountGateway?.let { TeamRepository(it) } }

    /** Lectura de la configuración del servidor con la sesión abierta. */
    val configGateway: ConfigGateway? get() = accountGateway

    /** Descarga automática de la configuración (ver [ConfigDownload.runAutomatic]). */
    private val autoConfig: ConfigDownload? by lazy {
        accountGateway?.let { ConfigDownload(it, configRepository, settingsRepository) }
    }

    /**
     * Perfiles habilitados en este teléfono: la sesión propia de cada persona y la huella de su
     * PIN, cifradas con una clave del Android Keystore (fuera de Room, preferencias y respaldos).
     */
    val profileVault = ProfileVault(FileVaultStorage(context.applicationContext), KeystoreCipher(), time::nowMillis)

    /** Cliente principal de Supabase: la cuenta y el envío de la cola usan la sesión de quien desbloqueó. */
    private val accountGateway: SupabaseAccountGateway? by lazy { accountConfig?.let {
            // Al renovarse la sesión (p. ej. volvió la red tras operar sin conexión), envía lo pendiente.
            SupabaseAccountGateway(it, profileVault, onSessionReady = { syncController.request(SyncTrigger.NETWORK_AVAILABLE) })
        } }

    /** Selección de perfil y PIN. null si esta versión no trae servidor configurado. */
    val quickAccess: QuickAccess? by lazy {
        accountGateway?.let { gw ->
            QuickAccess(
                profileVault, gw, operatorRepository, appScope,
                exclusive = { block -> syncController.exclusive { block() } },
                // También sus solicitudes abiertas: solo su sesión las envía, consulta y aplica.
                unsentFor = { outboxStore.unsentFor(it) + database.authorizationRequestDao().countOpenFor(it, time.nowMillis()) },
            )
        }
    }

    // Nombre visible en el panel. Sin prefijo: la base de DEV es también la de operación real (30-10-2026).
    private val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(60)

    /** Último paso a segundo plano (reloj monotónico); 0 = la app está a la vista. */
    @Volatile
    var backgroundSince: Long = 0L

    /**
     * Envío de la cola (fase 6). Apagado hasta que alguien lo active en el panel; usa la
     * misma sesión que la cuenta. El nombre del teléfono marca sus datos como de prueba.
     */
    val syncSettings = SyncSettings(database, time)
    private val outboxStore = RoomOutboxStore(database, syncOutbox, syncSettings)
    val syncController = SyncController(
        scope = appScope,
        settings = syncSettings,
        store = outboxStore,
        unsentCount = syncOutbox.unsentCount,
        isConfigured = accountConfig != null,
        transportFactory = { accountGateway?.syncTransport(deviceName) },
        background = WorkManagerBackgroundSync(context.applicationContext),
        othersFactory = { otherAuthorsTransports() },
        afterPass = {
            quickAccess?.releaseSent()
            // Tarifas y medios de pago los cambia el dueño en el panel: el teléfono los baja solo.
            if (Cliente.CONFIG_DESDE_PANEL) autoConfig?.runAutomatic(time.nowMillis())
            // Lo recién enviado (p. ej. una salida) ya está en el servidor: los demás teléfonos lo ven.
            sharedStaysPoller.poke()
        },
        authorizations = authorizationRepository,
        alwaysOn = Cliente.ENVIO_OBLIGATORIO,
    )

    /** Lo último que el servidor dejó en conflicto o rechazó, para mostrar el motivo. */
    val syncProblems: Flow<List<SyncOperationEntity>> by lazy { database.syncOperationDao().observeProblems(20) }

    /** Lo que aún se enviará desde este teléfono, por autor, con su nombre y si su sesión está aquí. */
    val unsentByAuthor: Flow<List<AuthorUnsent>> by lazy {
        // Los perfiles se vuelven a mirar cuando cambian (alguien quitado, habilitado o borrado).
        combine(syncSettings.unsentByActor, quickAccess?.profiles ?: flowOf(emptyList())) { rows, _ -> rows }
            .map { rows ->
                rows.map { r ->
                    val id = r.actorUserRef
                    val (name, reach) = when {
                        id == null -> null to AuthorReach.ANY_SESSION
                        else -> quickAccess?.reachOf(id) ?: (null to AuthorReach.NO_SESSION)
                    }
                    AuthorUnsent(id, name, reach, r.count, r.oldestAt)
                }.sortedBy { it.oldestAt }
            }
    }

    /**
     * Un envío por cada persona con operaciones pendientes y sesión guardada en el teléfono,
     * salvo quien está desbloqueado (su sesión ya la usa el cliente principal).
     */
    private suspend fun otherAuthorsTransports(): List<com.estacionamiento.domain.sync.SyncTransport> {
        val config = accountConfig ?: return emptyList()
        val active = quickAccess?.unlocked?.value
        // También quien espera la decisión de una solicitud: se envía y se consulta con su sesión.
        val pending = database.syncOperationDao().pendingActors().toSet() + database.authorizationRequestDao().openRequesters()
        if (pending.isEmpty()) return emptyList()
        val stored = withContext(Dispatchers.IO) { profileVault.sessions().keys }
        return (pending intersect stored).filter { it != active }
            .map { SupabaseAccountGateway.userSyncTransport(config, profileVault, it, deviceName) }
    }

    /**
     * Vehículos compartidos entre teléfonos: cada [SharedStaysPoller.DEFAULT_INTERVAL_MILLIS] baja
     * lo que registraron los demás (ver [SharedStays]). Solo con la app a la vista, alguien
     * desbloqueado y el envío activo; sin red no hace nada y la operación sigue igual.
     */
    val sharedStays = SharedStays(database, syncOutbox, time, pausedStays) { accountGateway }
    val sharedStaysPoller = SharedStaysPoller(
        scope = appScope,
        shouldRun = {
            accountConfig != null && backgroundSince == 0L && _online.value != false &&
                quickAccess?.unlocked?.value != null && (Cliente.ENVIO_OBLIGATORIO || syncSettings.isEnabled())
        },
        runOnce = {
            val r = sharedStays.runOnce()
            if (r != SharedStaysReport()) {
                techLog.add("Otros teléfonos: ${r.imported} nuevos, ${r.closedElsewhere} salieron allá, ${r.removed} quitados")
            }
        },
    )

    /** Arranca la lectura de otros teléfonos. Llamar en el hilo principal: crea el cliente de Supabase. */
    fun startSharedStays() {
        // Crea aquí el acceso rápido (y con él el cliente), no en el hilo de la lectura.
        if (accountConfig == null || quickAccess == null) return
        sharedStaysPoller.start()
    }

    private val _online = MutableStateFlow<Boolean?>(null)

    /** Hay una red por defecto (no garantiza que el servidor responda). null = aún no se sabe. Solo para mostrar. */
    val online: StateFlow<Boolean?> = _online.asStateFlow()

    /** Avisa al envío cuando vuelve la red. Se registra una sola vez, al arrancar. */
    private fun watchNetwork(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            _online.value = cm.activeNetwork != null
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _online.value = true
                    syncController.request(SyncTrigger.NETWORK_AVAILABLE)
                    sharedStaysPoller.poke()
                }

                override fun onLost(network: Network) {
                    _online.value = false
                }
            })
        }
    }

    private lateinit var startup: kotlinx.coroutines.Job

    /**
     * Quien quedó identificado y tiene la caja abierta en este teléfono (la abrió él), o null.
     * Mientras la caja siga abierta no se le pide el PIN al volver a la app.
     */
    suspend fun openShiftOperator(): String? {
        val ref = database.operatorRef() ?: return null
        return ref.takeIf { database.shiftDao().open()?.userRef == it }
    }

    /**
     * Al abrir la app: si quien tenía la caja abierta sigue identificado, retoma su sesión sin
     * PIN. Llamar en el hilo principal (crea el cliente de Supabase). Si no se puede, vuelve a
     * la selección de perfil como siempre.
     */
    suspend fun resumeOpenShiftOperator() {
        startup.join()
        val userId = openShiftOperator() ?: return
        val qa = quickAccess
        val ok = qa != null && runCatching { qa.resume(userId, database.unlockMethod()) }.getOrDefault(false)
        if (!ok) runCatching { operatorRepository.clear("inicio_de_la_app") }
    }

    init {
        // Al arrancar se elige perfil y se ingresa el PIN otra vez, salvo quien tiene la caja
        // abierta en este teléfono: lo retoma [resumeOpenShiftOperator] sin pedir el PIN.
        startup = appScope.launch {
            runCatching { if (openShiftOperator() == null) operatorRepository.clear("inicio_de_la_app") }
        }
        // Versiones anteriores guardaban la sesión en preferencias, sin cifrar: se borra.
        appScope.launch { runCatching { SettingsSessionManager().deleteSession() } }
        appScope.launch { runCatching { printService.recoverInterrupted() } }
        appScope.launch { runCatching { syncOutbox.recoverInterrupted() } }
        watchNetwork(context.applicationContext)
    }
}
