package com.mdm.client.data.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.mdm.client.BuildConfig
import com.mdm.client.commands.handlers.InputInjectionHandler
import com.mdm.client.core.ClientInfo
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okio.ByteString

data class WsCommandMessage(
        @SerializedName("type") val type: String,
        @SerializedName("commandId") val commandId: Int,
        @SerializedName("commandType") val commandType: String,
        @SerializedName("parameters") val parameters: String?,
        @SerializedName("priority") val priority: Int
)

data class WsResultMessage(
        val type: String = "RESULT",
        val commandId: Int,
        val success: Boolean,
        val resultJson: String?,
        val errorMessage: String?
)

data class WsStatusMessage(
        val type: String = "STATUS",
        val batteryLevel: Int?,
        val storageAvailableMB: Long?,
        val kioskModeEnabled: Boolean,
        val cameraDisabled: Boolean,
        val ipAddress: String?
)

interface WsEventListener {
    fun onConnected()
    fun onDisconnected(reason: String)
    fun onCommand(msg: WsCommandMessage)
    fun onError(error: String)

    /** El servidor rechazó el token del dispositivo (401/403): hay que limpiar sesión y re-registrarse. */
    fun onAuthRejected() {}
}

class MdmWebSocketClient(
    private val token: String,
    private val context: Context
) {

    private val TAG = "WSClient"
    private val gson: Gson = GsonBuilder().create()
    
    private val inputHandler = InputInjectionHandler(context)

    private val wsUrl =
            BuildConfig.SERVER_URL
                    .replace("http://", "ws://")
                    .replace("https://", "wss://")
                    .trimEnd('/') + "/ws/device"

        private val client =
            OkHttpClient.Builder()
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .pingInterval(25, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(false) // ★ CRÍTICO: Evitar que OkHttp spamee reconexiones por su cuenta
                    .build()

    private var webSocket: WebSocket? = null
    private var listener: WsEventListener? = null

    @Volatile
    var isConnected = false
        private set

    private val isConnecting = AtomicBoolean(false)

    // Backoff y decisiones de reintento: ver ReconnectPolicy (probada con JUnit).
    private val policy = ReconnectPolicy()

    // Un único reintento pendiente a la vez: el anterior se cancela antes de programar otro
    // (antes cada desconexión encolaba el suyo y podían abrirse sockets paralelos).
    private val mainHandler = Handler(Looper.getMainLooper())

    private val reconnectRunnable = Runnable {
        if (!isConnected && policy.shouldReconnect) {
            policy.recordAttempt()
            performConnection()
        }
    }

    fun connect(eventListener: WsEventListener) {
        if (isConnected || isConnecting.getAndSet(true)) return
        listener = eventListener
        policy.start()
        performConnection()
    }

    private fun performConnection() {

        val request =
                Request.Builder()
                        .url(wsUrl)
                        .header("Device-Token", token)
                        .header(ClientInfo.HEADER_PROTOCOL, ClientInfo.PROTOCOL_VERSION.toString())
                        .header(ClientInfo.HEADER_APP_VERSION, ClientInfo.appVersion)
                        .build()

        webSocket =
                client.newWebSocket(
                        request,
                        object : WebSocketListener() {

                            override fun onOpen(ws: WebSocket, response: Response) {
                                isConnected = true
                                isConnecting.set(false)
                                policy.onConnected()
                                Log.i(TAG, "WS conectado")
                                listener?.onConnected()
                            }

                            override fun onMessage(ws: WebSocket, text: String) {
                                handleIncoming(text)
                            }

                            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                                handleDisconnect(reason, policy.onClosed(code, reason))
                            }

                            override fun onFailure(
                                    ws: WebSocket,
                                    t: Throwable,
                                    response: Response?
                            ) {
                                Log.w(TAG, "WS onFailure: ${t.javaClass.simpleName}: ${t.message} (http=${response?.code})")
                                handleDisconnect(
                                        t.message ?: "unknown_error",
                                        policy.onFailure(response?.code)
                                )
                            }
                        }
                )
    }

    private fun handleDisconnect(reason: String, outcome: ReconnectPolicy.Outcome) {
        isConnected = false
        isConnecting.set(false)
        listener?.onDisconnected(reason)

        when (outcome) {
            ReconnectPolicy.Outcome.STOP_REPLACED ->
                    // Reconectar haría que las dos instancias se expulsen mutuamente en bucle.
                    Log.w(TAG, "Conexión reemplazada por otra instancia. Deteniendo reconexiones.")
            ReconnectPolicy.Outcome.STOP_AUTH_REJECTED -> {
                // Reintentar con el mismo token nunca funcionará: que el servicio se re-registre.
                Log.w(TAG, "Servidor rechazó el token (401/403). Deteniendo reconexiones.")
                listener?.onAuthRejected()
            }
            ReconnectPolicy.Outcome.RETRY -> {
                if (!policy.shouldReconnect) return // disconnect() explícito
                val delay = policy.nextDelayMs()
                Log.w(TAG, "Reintentando WS en ${delay}ms")
                mainHandler.removeCallbacks(reconnectRunnable)
                mainHandler.postDelayed(reconnectRunnable, delay)
            }
        }
    }

    private fun handleIncoming(text: String) {
        try {
            val base = gson.fromJson(text, Map::class.java)
            val type = base["type"] as? String ?: return

            when (type.uppercase()) {
                "COMMAND" -> listener?.onCommand(gson.fromJson(text, WsCommandMessage::class.java))
                "PING" -> sendJson("""{"type":"PONG"}""")
                // Señalización WebRTC retransmitida por el servidor desde el panel
                "RTC_REQUEST", "RTC_ANSWER", "RTC_ICE" ->
                    com.mdm.client.webrtc.WebRtcScreenStreamer.onSignal(type, text)
                "STOP_SCREEN_STREAM" -> com.mdm.client.webrtc.WebRtcScreenStreamer.stop()
                "INPUT" -> {
                    val result = inputHandler.processInput(text)
                    if (!result.success) {
						Log.w(TAG, "Input fallido: ${result.errorMessage}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Parse error ${e.message}")
        }
    }

    fun sendResult(id: Int, success: Boolean, result: String?, error: String?): Boolean {
        return sendJson(
                gson.toJson(
                        WsResultMessage(
                                commandId = id,
                                success = success,
                                resultJson = result,
                                errorMessage = error
                        )
                )
        )
    }

    fun sendStatus(
            battery: Int?,
            storage: Long?,
            kiosk: Boolean,
            cam: Boolean,
            ip: String?
    ): Boolean {
        val msg =
                WsStatusMessage(
                        batteryLevel = battery,
                        storageAvailableMB = storage,
                        kioskModeEnabled = kiosk,
                        cameraDisabled = cam,
                        ipAddress = ip
                )
        return sendJson(gson.toJson(msg))
    }

    fun sendJson(json: String): Boolean {
        return try {
            webSocket?.send(json) ?: false
        } catch (e: Exception) {
            false
        }
    }

    fun sendBinary(data: ByteArray): Boolean {
        return webSocket?.send(ByteString.of(*data)) ?: false
    }

    fun disconnect() {
        policy.stop()
        mainHandler.removeCallbacks(reconnectRunnable)
        webSocket?.close(1000, null)
        webSocket = null
        isConnected = false
    }
}