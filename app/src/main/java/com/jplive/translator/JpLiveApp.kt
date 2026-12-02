package com.jplive.translator

import com.jplive.translator.util.systemService
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.jplive.translator.translate.TranslatorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class JpLiveApp : Application() {

    /** Ámbito de vida de la aplicación (tareas que no dependen de una pantalla). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Descarga/verificación del modelo offline JA -> ES al iniciar la app.
        appScope.launch { TranslatorManager.get().ensureModel() }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIF_CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        systemService<NotificationManager>().createNotificationChannel(channel)
    }

    companion object {
        const val NOTIF_CHANNEL_ID = "jplive_service"
    }
}
