package com.mdm.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.mdm.client.core.Constants
import com.mdm.client.webrtc.WebRtcScreenStreamer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Servicio foreground de tipo `mediaProjection` dedicado a la captura de pantalla por WebRTC.
 *
 * Por qué existe: desde Android 14 (targetSdk 34) `MediaProjection` solo puede usarse mientras haya un
 * servicio foreground con tipo `mediaProjection` activo, y ese servicio debe llamar a `startForeground`
 * DESPUÉS de que el usuario concedió el permiso y ANTES de obtener la proyección. Por eso este servicio
 * es independiente de [MdmPollingService] (permanente, tipo dataSync/connectedDevice): esos dos tipos no
 * se pueden mezclar con mediaProjection sin que Android lance SecurityException al arrancar.
 *
 * Ciclo de vida: lo inicia [com.mdm.client.ui.ScreenCapturePermissionActivity] con el Intent del permiso,
 * y se detiene solo cuando la captura termina (comando STOP, revocación del sistema o error).
 */
class ScreenCaptureService : Service() {

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 1) Siempre promover a foreground primero: si el servicio se inició con startForegroundService
        //    y no llama a startForeground en 5 s, Android lanza una excepción fatal.
        try {
            ServiceCompat.startForeground(
                this,
                Constants.NOTIF_ID_CAPTURE,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            )
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo iniciar el servicio foreground de captura", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            WebRtcScreenStreamer.stop()
            stopSelf()
            return START_NOT_STICKY
        }

        val permissionData = IntentCompat.getParcelableExtra(intent ?: Intent(), EXTRA_PERMISSION_DATA, Intent::class.java)
        if (permissionData == null) {
            Log.w(TAG, "Sin datos de permiso de captura; deteniendo servicio")
            stopSelf()
            return START_NOT_STICKY
        }

        // 2) Cuando la captura termina por cualquier causa, este servicio también termina.
        WebRtcScreenStreamer.onStopped = { stopSelf() }

        // 3) La inicialización de WebRTC es pesada: fuera del hilo principal.
        worker.execute {
            val ok = WebRtcScreenStreamer.start(applicationContext, permissionData)
            // Si falló y no hay otra captura viva, no dejar el servicio (y su notificación) huérfano.
            if (!ok && !WebRtcScreenStreamer.isActive) stopSelf()
        }
        // No se reinicia solo: el token de proyección no sobrevive a un reinicio del proceso.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        WebRtcScreenStreamer.onStopped = null   // evita re-entrada stop() -> stopSelf()
        WebRtcScreenStreamer.stop()
        worker.shutdown()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                Constants.NOTIF_CHANNEL_SERVICE,
                getString(com.mdm.client.R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(com.mdm.client.R.string.notif_channel_desc)
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, Constants.NOTIF_CHANNEL_SERVICE)
            .setContentTitle(getString(com.mdm.client.R.string.notif_title))
            .setContentText("Compartiendo la pantalla con el administrador")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val EXTRA_PERMISSION_DATA = "permission_data"
        private const val ACTION_STOP = "com.mdm.client.action.STOP_SCREEN_CAPTURE"

        /** Arranca el servicio con el Intent devuelto por createScreenCaptureIntent(). */
        fun start(context: Context, permissionData: Intent) {
            val i = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_PERMISSION_DATA, permissionData)
            ContextCompat.startForegroundService(context, i)
        }
    }
}
