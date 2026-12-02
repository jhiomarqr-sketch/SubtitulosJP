package com.jplive.translator.util

import kotlinx.coroutines.flow.MutableStateFlow

/** Estado global observable compartido entre la UI, el servicio y la accesibilidad. */
object AppState {
    val serviceRunning = MutableStateFlow(false)
    val ocrActive = MutableStateFlow(false)
    val audioActive = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    val accessibilityConnected = MutableStateFlow(false)
    val lastMessage = MutableStateFlow<String?>(null)
    val bridgeActive = MutableStateFlow(false)
    /** Última lectura de la ventana de Google Traductor (para diagnóstico). */
    val bridgeDump = MutableStateFlow("")
}
