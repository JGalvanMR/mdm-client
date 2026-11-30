package com.mdm.client.webrtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mdm.client.BuildConfig
import com.mdm.client.commands.handlers.InputInjectionHandler
import com.mdm.client.commands.handlers.ScreenStreamHandler
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Transmite la pantalla del dispositivo por WebRTC.
 *
 * Roles: el dispositivo es el OFFERER (envía el video), el panel responde con el answer.
 * La señalización (offer/answer/ICE) viaja por el WebSocket existente /ws/device; el servidor
 * solo la retransmite. El video NO pasa por el servidor.
 *
 * Mensajes (JSON por WebSocket):
 *   device -> panel : rtc_offer {sdp, width, height} | rtc_ice {candidate, sdpMid, sdpMLineIndex}
 *   panel  -> device: rtc_request | rtc_answer {sdp} | rtc_ice {...}
 *
 * Limitación: una sola sesión de visualización a la vez (un PeerConnection).
 */
object WebRtcScreenStreamer {

    private const val TAG = "WebRtcStreamer"

    data class Quality(val width: Int, val height: Int, val fps: Int, val maxBitrate: Int)

    /** Parámetros recibidos con START_SCREEN_STREAM, a la espera del permiso de captura. */
    @Volatile var pendingQuality: Quality = Quality(720, 1560, 30, 2_000_000)

    private val gson = Gson()
    private val lock = Any()

    private var factory: PeerConnectionFactory? = null
    private var eglBase: EglBase? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var peer: PeerConnection? = null

    private var quality: Quality = pendingQuality
    // Estado de candidatos ICE. Candado PROPIO y nunca se llama a código nativo de WebRTC con él
    // tomado: los callbacks de WebRTC corren en su hilo de señalización, y las llamadas nativas
    // (setRemoteDescription, close...) esperan a ese hilo. Si el callback pidiera `lock` mientras
    // otro hilo lo tiene y espera al hilo de señalización, se produce un interbloqueo (visto en
    // pruebas: el lector del WebSocket quedaba bloqueado y la conexión se caía).
    private val iceLock = Any()
    private var remoteDescriptionSet = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()

    /**
     * Se invoca cuando una captura activa termina (comando STOP, revocación del sistema o error).
     * Lo usa ScreenCaptureService para detenerse junto con la captura.
     */
    @Volatile var onStopped: (() -> Unit)? = null

    val isActive: Boolean
        get() = synchronized(lock) { capturer != null }

    // ── Ciclo de vida ────────────────────────────────────────────────────────

    /**
     * Inicia la captura. [permissionData] es el Intent devuelto por createScreenCaptureIntent();
     * NO se debe convertir a MediaProjection antes (Android 14 solo permite un uso del token).
     */
    fun start(context: Context, permissionData: Intent): Boolean = synchronized(lock) {
        if (capturer != null) {
            Log.w(TAG, "Ya hay una captura activa")
            return false
        }
        val app = context.applicationContext
        quality = pendingQuality

        return try {
            ensureFactory(app)
            val f = factory!!
            val egl = eglBase!!

            val helper = SurfaceTextureHelper.create("ScreenCaptureThread", egl.eglBaseContext)
            val source = f.createVideoSource(/* isScreencast = */ true)

            val cap = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "MediaProjection detenida por el sistema/usuario")
                    stop()
                }
            })
            cap.initialize(helper, app, source.capturerObserver)
            cap.startCapture(quality.width, quality.height, quality.fps)

            textureHelper = helper
            videoSource = source
            capturer = cap
            videoTrack = f.createVideoTrack("screen0", source)

            // El escalado del input táctil usa estas dimensiones.
            InputInjectionHandler.streamWidth = quality.width
            InputInjectionHandler.streamHeight = quality.height

            createPeerAndOffer()
            Log.i(TAG, "Captura iniciada ${quality.width}x${quality.height}@${quality.fps}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error iniciando captura WebRTC", e)
            stop()
            false
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val wasActive = capturer != null || peer != null
        try { peer?.close() } catch (e: Exception) { Log.w(TAG, "peer.close: ${e.message}") }
        peer?.dispose()
        peer = null

        try { capturer?.stopCapture() } catch (e: Exception) { Log.w(TAG, "stopCapture: ${e.message}") }
        capturer?.dispose()
        capturer = null

        videoTrack?.dispose(); videoTrack = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null

        synchronized(iceLock) {
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()
        }

        if (wasActive) {
            sendSignal(mapOf("type" to "stream_stop"))
            onStopped?.invoke()
        }
    }

    // ── Señalización entrante ────────────────────────────────────────────────

    /** Procesa rtc_request / rtc_answer / rtc_ice enviados por el panel. */
    fun onSignal(type: String, json: String) {
        val msg = try { JsonParser.parseString(json).asJsonObject } catch (e: Exception) { return }
        synchronized(lock) {
            when (type.lowercase()) {
                "rtc_request" -> {
                    // Un viewer nuevo (o reconectado) pide negociar de nuevo.
                    if (capturer != null) createPeerAndOffer()
                    else Log.w(TAG, "rtc_request ignorado: no hay captura activa")
                }
                "rtc_answer" -> handleAnswer(msg)
                "rtc_ice" -> handleRemoteIce(msg)
                else -> Unit
            }
        }
    }

    private fun handleAnswer(msg: JsonObject) {
        val sdp = msg.str("sdp") ?: return
        val pc = peer ?: return
        pc.setRemoteDescription(
            object : SimpleSdpObserver("setRemote(answer)") {
                override fun onSetSuccess() {
                    // Corre en el hilo de señalización: NO tomar `lock` aquí (ver iceLock).
                    val pending = synchronized(iceLock) {
                        remoteDescriptionSet = true
                        pendingRemoteCandidates.toList().also { pendingRemoteCandidates.clear() }
                    }
                    pending.forEach { pc.addIceCandidate(it) }
                }
            },
            SessionDescription(SessionDescription.Type.ANSWER, sdp)
        )
    }

    private fun handleRemoteIce(msg: JsonObject) {
        val cand = msg.str("candidate") ?: return
        val ice = IceCandidate(
            msg.str("sdpMid"),
            if (msg.has("sdpMLineIndex") && !msg.get("sdpMLineIndex").isJsonNull) msg.get("sdpMLineIndex").asInt else 0,
            cand
        )
        val pc = peer ?: return
        val ready = synchronized(iceLock) {
            if (remoteDescriptionSet) true else { pendingRemoteCandidates.add(ice); false }
        }
        if (ready) pc.addIceCandidate(ice)
    }

    // ── Internos ─────────────────────────────────────────────────────────────

    private fun ensureFactory(app: Context) {
        if (factory != null) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions()
        )
        val egl = EglBase.create()
        eglBase = egl
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    private fun iceServers(): List<PeerConnection.IceServer> {
        val list = mutableListOf<PeerConnection.IceServer>()
        if (BuildConfig.STUN_URL.isNotBlank()) {
            list += PeerConnection.IceServer.builder(BuildConfig.STUN_URL).createIceServer()
        }
        if (BuildConfig.TURN_URL.isNotBlank()) {
            list += PeerConnection.IceServer.builder(BuildConfig.TURN_URL)
                .setUsername(BuildConfig.TURN_USER)
                .setPassword(BuildConfig.TURN_PASS)
                .createIceServer()
        }
        return list
    }

    private fun createPeerAndOffer() {
        val f = factory ?: run { Log.w(TAG, "createPeerAndOffer: sin factory"); return }
        val track = videoTrack ?: run { Log.w(TAG, "createPeerAndOffer: sin videoTrack"); return }
        Log.i(TAG, "Creando PeerConnection y offer")

        // Recrear el peer: así un viewer que se une tarde recibe una negociación limpia.
        peer?.close(); peer?.dispose(); peer = null
        synchronized(iceLock) {
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()
        }

        val config = PeerConnection.RTCConfiguration(iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                sendSignal(
                    mapOf(
                        "type" to "rtc_ice",
                        "candidate" to c.sdp,
                        "sdpMid" to c.sdpMid,
                        "sdpMLineIndex" to c.sdpMLineIndex
                    )
                )
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                Log.i(TAG, "PeerConnection: $state")
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) { Log.i(TAG, "Signaling: $s") }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) { Log.i(TAG, "ICE: $s") }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { Log.i(TAG, "ICE gathering: $s") }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: org.webrtc.MediaStream) {}
            override fun onRemoveStream(s: org.webrtc.MediaStream) {}
            override fun onDataChannel(d: org.webrtc.DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: org.webrtc.RtpReceiver, s: Array<out org.webrtc.MediaStream>) {}
        }) ?: run {
            Log.e(TAG, "createPeerConnection devolvió null")
            return
        }
        peer = pc

        val sender = pc.addTrack(track, listOf("stream0"))
        // Pantalla: conservar nitidez/resolución antes que fluidez, y limitar bitrate.
        sender?.let {
            val params = it.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = quality.maxBitrate
                enc.maxFramerate = quality.fps
            }
            it.parameters = params
        }

        pc.createOffer(object : SimpleSdpObserver("createOffer") {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SimpleSdpObserver("setLocal(offer)") {
                    override fun onSetSuccess() {
                        sendSignal(
                            mapOf(
                                "type" to "rtc_offer",
                                "sdp" to desc.description,
                                // El panel escala las coordenadas del input con estas dimensiones.
                                "width" to quality.width,
                                "height" to quality.height
                            )
                        )
                    }
                }, desc)
            }
        }, MediaConstraints())
    }

    private fun sendSignal(payload: Map<String, Any?>) {
        val ws = ScreenStreamHandler.WebSocketHolder.instance
        if (ws == null) {
            Log.w(TAG, "Sin WebSocket: señal ${payload["type"]} descartada")
            return
        }
        ws.sendJson(gson.toJson(payload))
    }

    private fun JsonObject.str(key: String): String? =
        if (has(key) && !get(key).isJsonNull) get(key).asString else null

    private open class SimpleSdpObserver(private val label: String) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) { Log.e(TAG, "$label create fail: $error") }
        override fun onSetFailure(error: String?) { Log.e(TAG, "$label set fail: $error") }
    }
}
