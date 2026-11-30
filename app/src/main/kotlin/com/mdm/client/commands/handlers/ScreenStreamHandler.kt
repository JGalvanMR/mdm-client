package com.mdm.client.commands.handlers

import android.content.Context
import android.content.Intent
import android.util.Log
import com.mdm.client.core.ExecutionResult
import com.mdm.client.data.network.MdmWebSocketClient
import com.mdm.client.webrtc.WebRtcScreenStreamer
import org.json.JSONObject

/**
 * Comandos START/STOP_SCREEN_STREAM. El transporte de video es WebRTC
 * (ver [WebRtcScreenStreamer]); este handler solo valida parámetros y pide el permiso de captura.
 */
class ScreenStreamHandler(private val context: Context) {
    private val TAG = "ScreenStreamHandler"

    fun start(parametersJson: String?): ExecutionResult {
        if (WebRtcScreenStreamer.isActive) return ExecutionResult.failure("Streaming ya activo")

        val quality = parseQuality(parametersJson)
                ?: return ExecutionResult.failure("Parámetros de streaming inválidos")
        // Se guarda de forma estática: la actividad de permiso corre aparte de este handler.
        WebRtcScreenStreamer.pendingQuality = quality

        return try {
            val intent = Intent(context, com.mdm.client.ui.ScreenCapturePermissionActivity::class.java)
                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            ExecutionResult.success("""{"status":"waiting_permission"}""")
        } catch (e: Exception) {
            Log.e(TAG, "Error al solicitar permiso", e)
            ExecutionResult.failure("No se pudo solicitar permiso: ${e.message}")
        }
    }

    fun stop(): ExecutionResult {
        WebRtcScreenStreamer.stop()
        return ExecutionResult.success("""{"status":"stopped"}""")
    }

    /** Devuelve null si algún valor está fuera de rango. */
    private fun parseQuality(json: String?): WebRtcScreenStreamer.Quality? {
        val obj = try { if (json.isNullOrBlank()) JSONObject() else JSONObject(json) }
        catch (e: Exception) { return null }

        val width = obj.optInt("width", 720)
        val height = obj.optInt("height", 1560)
        val fps = obj.optInt("fps", 30)
        val bitrate = obj.optInt("bitrate", 2_000_000)

        if (width !in 240..2160 || height !in 240..4096) return null
        if (fps !in 5..60) return null
        if (bitrate !in 100_000..8_000_000) return null
        return WebRtcScreenStreamer.Quality(width, height, fps, bitrate)
    }

    object WebSocketHolder {
        @Volatile var instance: MdmWebSocketClient? = null
    }
}
