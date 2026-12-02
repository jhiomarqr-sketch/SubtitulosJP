package com.jplive.translator.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.jplive.translator.util.AppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/** Señales que la accesibilidad envía al servicio de traducción. */
enum class ScrollSignal {
    /** Empezó un nuevo desplazamiento: borrar traducciones desfasadas. */
    STARTED,
    /** El usuario dejó de deslizar durante 350 ms: capturar y traducir. */
    SETTLED,
    /** Cambió la ventana/app en primer plano: borrar traducciones. */
    WINDOW_CHANGED
}

object ScrollEventBus {
    private val _events = MutableSharedFlow<ScrollSignal>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<ScrollSignal> = _events

    fun emit(signal: ScrollSignal) {
        _events.tryEmit(signal)
    }
}

/**
 * Escucha TYPE_VIEW_SCROLLED y aplica un debounce de 350 ms con corrutinas.
 * No lee el contenido de las ventanas (canRetrieveWindowContent = false).
 */
class ScrollAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var settleJob: Job? = null
    private var scrolling = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppState.accessibilityConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()
        if (pkg == packageName || pkg == "com.android.systemui") return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> onScroll()
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                settleJob?.cancel()
                scrolling = false
                ScrollEventBus.emit(ScrollSignal.WINDOW_CHANGED)
            }
        }
    }

    private fun onScroll() {
        if (!scrolling) {
            scrolling = true
            ScrollEventBus.emit(ScrollSignal.STARTED)
        }
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(DEBOUNCE_MS)
            scrolling = false
            ScrollEventBus.emit(ScrollSignal.SETTLED)
        }
    }

    override fun onInterrupt() {
        settleJob?.cancel()
        scrolling = false
    }

    override fun onDestroy() {
        AppState.accessibilityConnected.value = false
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val DEBOUNCE_MS = 350L
    }
}
