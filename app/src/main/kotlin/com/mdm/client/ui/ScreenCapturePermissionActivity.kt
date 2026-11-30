package com.mdm.client.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import com.mdm.client.service.ScreenCaptureService

class ScreenCapturePermissionActivity : Activity() {
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private val REQUEST_CODE = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mediaProjectionManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mediaProjectionManager.createScreenCaptureIntent(), REQUEST_CODE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_CODE && resultCode == RESULT_OK && data != null) {
            // No llamar getMediaProjection() aquí: WebRTC (ScreenCapturerAndroid) lo hace
            // internamente y Android 14 solo permite consumir este Intent una vez.
            // La captura corre en un servicio foreground de tipo mediaProjection (requisito Android 14).
            ScreenCaptureService.start(applicationContext, data)
        } else {
            Log.w("ScreenCapture", "Permiso de captura denegado")
        }
        finish()
    }
}
