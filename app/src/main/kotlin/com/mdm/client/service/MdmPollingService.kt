package com.mdm.client.service

import android.app.*
import android.content.*
import android.os.*
import androidx.core.app.NotificationCompat
import com.mdm.client.commands.CommandExecutor
import com.mdm.client.commands.handlers.ScreenStreamHandler
import com.mdm.client.core.*
import com.mdm.client.data.models.CommandType
import com.mdm.client.data.network.*
import com.mdm.client.data.network.ApiClient
import com.mdm.client.data.prefs.DevicePrefs
import kotlinx.coroutines.*

class MdmPollingService : Service() {

    private lateinit var prefs: DevicePrefs
    private lateinit var apiClient: ApiClient
    private lateinit var registrar: RegistrationManager
    private lateinit var executor: CommandExecutor

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var wsClient: MdmWebSocketClient
    private var isRunning = false
    private var isWsMode = false

    // ════════════════════════════════════════════════════════════════════════
    // LIFECYCLE
    // ════════════════════════════════════════════════════════════════════════

    override fun onCreate() {
        super.onCreate()

        prefs = DevicePrefs(this)
        apiClient = ApiClient()
        registrar = RegistrationManager(this, apiClient, prefs)
        executor = CommandExecutor(this)

        // CRÍTICO: el canal DEBE existir antes de llamar a startForeground().
        // En Android 8+ (API 26) startForeground() valida que el channelId
        // referenciado en la notificación esté registrado en NotificationManager.
        // Si no existe → CannotPostForegroundServiceNotificationException → crash.
        // createNotificationChannel() es idempotente: llamarlo varias veces es seguro.
        createNotificationChannel()

        startForeground(Constants.NOTIF_ID_SERVICE, buildNotification("Iniciando..."))
        startWatchdog()
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (!isRunning) {
            isRunning = true
            scope.launch { init() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        scope.cancel()
        ScreenStreamHandler.WebSocketHolder.instance = null
        if (::wsClient.isInitialized) wsClient.disconnect()
        super.onDestroy()
    }

    // ════════════════════════════════════════════════════════════════════════
    // CANAL DE NOTIFICACIÓN
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Registra el canal de notificación del servicio en el sistema.
     *
     * Reglas:
     * - Debe llamarse ANTES de startForeground() (llamado en onCreate).
     * - Es idempotente: el sistema ignora la llamada si el canal ya existe.
     * - IMPORTANCE_LOW → sin sonido ni vibración para una notificación permanente de servicio; no
     * molesta al usuario pero cumple el requisito del sistema.
     * - setShowBadge(false) → no muestra badge en el ícono de la app.
     */
    private fun createNotificationChannel() {
        val channel =
                NotificationChannel(
                                Constants.NOTIF_CHANNEL_SERVICE, // "mdm_service_channel"
                                getString(
                                        com.mdm.client.R.string.notif_channel_name
                                ), // "MDM Service"
                                NotificationManager.IMPORTANCE_LOW
                        )
                        .apply {
                            description = getString(com.mdm.client.R.string.notif_channel_desc)
                            setShowBadge(false)
                            enableVibration(false)
                            enableLights(false)
                        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    // ════════════════════════════════════════════════════════════════════════
    // NOTIFICACIÓN PERSISTENTE
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Construye la notificación del foreground service.
     *
     * channelId usa Constants.NOTIF_CHANNEL_SERVICE ("mdm_service_channel"), que es el mismo canal
     * registrado en createNotificationChannel(). Antes usaba el literal "mdm" que nunca fue
     * registrado → causa del crash.
     */
    private fun buildNotification(text: String, isError: Boolean = false): Notification {
        return NotificationCompat.Builder(this, Constants.NOTIF_CHANNEL_SERVICE)
                .setContentTitle(getString(com.mdm.client.R.string.notif_title))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true) // No se puede descartar deslizando
                .setOnlyAlertOnce(true) // No re-suena en cada update
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
    }

    private fun updateNotification(text: String, isError: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(Constants.NOTIF_ID_SERVICE, buildNotification(text, isError))
    }

    // ════════════════════════════════════════════════════════════════════════
    // INICIALIZACIÓN (REGISTRO + CONEXIÓN WS)
    // ════════════════════════════════════════════════════════════════════════

    private suspend fun init() {
        val registered = registrar.ensureRegistered()

        if (!registered) {
            updateNotification("Error de registro. Reintentando...", isError = true)
            delay(10_000)
            init()
            return
        }

        connectWS()
    }

        // ════════════════════════════════════════════════════════════════════════
    // WEBSOCKET (TIEMPO REAL)
    // ════════════════════════════════════════════════════════════════════════

    // ★ FIX: Usar una variable de bloqueo para evitar llamadas simultáneas
    private var isWsConnecting = false

    private fun connectWS() {
        val token =
                prefs.deviceToken
                        ?: run {
                            updateNotification("Sin token — registrando...", isError = true)
                            scope.launch {
                                val ok = registrar.ensureRegistered()
                                if (ok) connectWS()
                            }
                            return
                        }

        // ★ FIX: Prevenir múltiples llamadas paralelas a connectWS
        if (isWsConnecting) return
        isWsConnecting = true

        // ★ FIX CRÍTICO: Reutilizar la misma instancia si ya existe.
        // Si creamos MdmWebSocketClient() aquí dentro, el isConnecting interno no sirve de nada
        // porque siempre será un objeto nuevo.
        // También se recrea si el token cambió (re-registro tras un 401/403).
        if (!::wsClient.isInitialized || wsToken != token) {
            if (::wsClient.isInitialized) wsClient.disconnect()
            wsClient = MdmWebSocketClient(token, this)
            wsToken = token
        }

        wsClient.connect(
                object : WsEventListener {

                    override fun onConnected() {
                        isWsConnecting = false // Liberar el bloqueo
                        isWsMode = true
                        updateNotification("Tiempo real activo")
                        startHeartbeat()
                        ScreenStreamHandler.WebSocketHolder.instance = wsClient
                    }

                    override fun onDisconnected(reason: String) {
                        isWsConnecting = false // Liberar el bloqueo
                        isWsMode = false
                        updateNotification("Desconectado, reconectando...", isError = true)
                        ScreenStreamHandler.WebSocketHolder.instance = null
                        
                        // No llamar a startPolling(), el watchdog se encargará de reconnectar
                    }

                    override fun onCommand(msg: WsCommandMessage) {
                        scope.launch { executeCommand(msg) }
                    }

                    override fun onError(error: String) {
                        isWsConnecting = false // Liberar el bloqueo
                        updateNotification("Error WS: $error", isError = true)
                    }

                    override fun onAuthRejected() {
                        reRegisterAfterAuthRejected()
                    }
                }
        )
    }

    private var wsToken: String? = null
    private var lastReRegisterAtMs = 0L

    /**
     * El servidor rechazó el token (401/403): fue revocado, el dispositivo se borró o la BD se
     * reinició. Se descarta la sesión y se registra de nuevo para obtener un token válido.
     * Si el dispositivo está desactivado a propósito, el servidor devolverá un token inactivo y
     * volverá a rechazarlo; por eso hay un mínimo de [REREGISTER_MIN_INTERVAL_MS] entre intentos.
     */
    private fun reRegisterAfterAuthRejected() {
        val now = SystemClock.elapsedRealtime()
        if (lastReRegisterAtMs != 0L && now - lastReRegisterAtMs < REREGISTER_MIN_INTERVAL_MS) {
            MdmLog.w("MdmPollingService", "Token rechazado otra vez; se espera antes de re-registrar")
            return
        }
        lastReRegisterAtMs = now

        scope.launch {
            MdmLog.w("MdmPollingService", "Token rechazado por el servidor: re-registrando dispositivo")
            isWsConnecting = false
            prefs.clearSession()
            // connectWS() obtiene el token nuevo (o vuelve a registrar si aún no hay) y crea un cliente nuevo.
            connectWS()
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // EJECUCIÓN DE COMANDOS
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Ejecuta un comando garantizando que SIEMPRE se reporte un resultado:
     * - cualquier excepción de un handler se convierte en un fallo reportable;
     * - un handler colgado se corta por timeout (runInterruptible interrumpe el hilo bloqueado).
     * Sin esto, un comando que lanzaba o se colgaba quedaba en estado "Sent" para siempre.
     */
    private suspend fun executeCommand(cmd: WsCommandMessage) {
        val timeoutMs = commandTimeoutMs(cmd.commandType)
        val result =
                try {
                    withTimeoutOrNull(timeoutMs) {
                        runInterruptible(Dispatchers.IO) {
                            executor.execute(cmd.commandType, cmd.parameters)
                        }
                    }
                            ?: ExecutionResult.failure(
                                    "Tiempo de espera agotado (${timeoutMs / 1000}s) ejecutando ${cmd.commandType}"
                            )
                } catch (e: CancellationException) {
                    throw e // el servicio se está cerrando: no es un fallo del comando
                } catch (e: Throwable) {
                    MdmLog.e("MdmPollingService", "Error ejecutando ${cmd.commandType}", e)
                    ExecutionResult.failure(
                            "Error interno ejecutando ${cmd.commandType}: " +
                                    "${e.javaClass.simpleName}: ${e.message?.take(200) ?: "sin detalle"}"
                    )
                }

        val sent =
                wsClient.sendResult(
                        cmd.commandId, result.success, result.resultJson, result.errorMessage
                )
        if (!sent) {
            MdmLog.w(
                    "MdmPollingService",
                    "Resultado del comando ${cmd.commandId} NO enviado (WS caído)"
            )
        }
    }

    /** Tiempo máximo por comando. Los que descargan o esperan al usuario necesitan más margen. */
    private fun commandTimeoutMs(commandType: String): Long =
            when (commandType) {
                CommandType.INSTALL_APP -> 180_000L
                CommandType.UNINSTALL_APP, CommandType.CLEAR_APP_DATA -> 60_000L
                CommandType.GET_LOCATION, CommandType.TAKE_SCREENSHOT -> 45_000L
                else -> 30_000L
            }

    // ════════════════════════════════════════════════════════════════════════
    // POLLING (FALLBACK)
    // Se activa solo cuando el WebSocket no está disponible.
    // ════════════════════════════════════════════════════════════════════════

    private fun startPolling() {
        scope.launch {
            while (isRunning && !isWsMode) {
                delay(30_000)
                // Aquí podrías añadir un poll HTTP explícito si el servidor
                // lo requiere cuando WS está caído. Por ahora el watchdog
                // reintenta la conexión WS automáticamente.
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // HEARTBEAT (cada 60s cuando WS activo)
    // ════════════════════════════════════════════════════════════════════════

    private var heartbeatJob: Job? = null

    private fun startHeartbeat() {
        // Un solo bucle de heartbeat: antes cada reconexión añadía otro y se multiplicaban los STATUS.
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isRunning && isWsMode) {
                val collector = TelemetryCollector(this@MdmPollingService)
                val telemetry = collector.collect()

                wsClient.sendStatus(
                        battery = telemetry.batteryLevel,
                        storage = telemetry.storageAvailableMB,
                        kiosk = telemetry.kioskModeEnabled,
                        cam = telemetry.cameraDisabled,
                        ip = telemetry.ipAddress
                )

                delay(60_000)
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // WATCHDOG
    // Cada 60s verifica si el WS sigue activo; si no, intenta reconectar.
    // Esto garantiza resiliencia ante drops de red sin race conditions.
    // ════════════════════════════════════════════════════════════════════════

    private fun startWatchdog() {
        scope.launch {
            while (isRunning) {
                delay(60_000)
                if (!isWsMode) {
                    MdmLog.w("MdmPollingService", "Watchdog: WS caído, intentando reconectar...")
                    connectWS()
                }
            }
        }
    }

    private companion object {
        /** Mínimo entre re-registros por token rechazado (evita bucles con dispositivos desactivados). */
        const val REREGISTER_MIN_INTERVAL_MS = 5 * 60_000L
    }
}
