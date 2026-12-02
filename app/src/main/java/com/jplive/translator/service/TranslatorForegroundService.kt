package com.jplive.translator.service

import com.jplive.translator.util.systemService
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.jplive.translator.JpLiveApp
import com.jplive.translator.R
import com.jplive.translator.audio.AudioSubtitlePipeline
import com.jplive.translator.ocr.ScreenCapturer
import com.jplive.translator.ocr.ScrollOcrController
import com.jplive.translator.overlay.ControlBubble
import com.jplive.translator.overlay.SubtitleOverlay
import com.jplive.translator.overlay.TranslationOverlay
import com.jplive.translator.translate.TranslatorManager
import com.jplive.translator.ui.MainActivity
import com.jplive.translator.util.AppState
import com.jplive.translator.util.PermissionUtils
import com.jplive.translator.util.Prefs
import com.jplive.translator.whisper.WhisperEngine
import com.jplive.translator.audio.RmsSpeechDetector
import com.jplive.translator.audio.SileroSpeechDetector
import com.jplive.translator.audio.SpeechDetector
import com.jplive.translator.audio.VadConfig
import com.jplive.translator.engine.LlmTranslationEngine
import com.jplive.translator.engine.MlKitTranslationEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.jplive.translator.util.ModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ÚNICO servicio en primer plano (foregroundServiceType="mediaProjection").
 * Un solo permiso de MediaProjection alimenta:
 *   - Módulo A: VirtualDisplay + ImageReader → OCR → overlay de traducciones.
 *   - Módulo B: AudioPlaybackCapture → whisper.cpp → subtítulos flotantes.
 * Ambos módulos pueden activarse por separado o a la vez.
 */
class TranslatorForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private val translator = TranslatorManager.get()

    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null

    private var translationOverlay: TranslationOverlay? = null
    private var subtitleOverlay: SubtitleOverlay? = null
    private var bubble: ControlBubble? = null

    private var ocr: ScrollOcrController? = null
    private var ocrEventsJob: Job? = null

    private var whisper: WhisperEngine? = null
    private var llm: LlmTranslationEngine? = null
    private val llmMutex = Mutex()
    private var warnedNoLlm = false
    private val quickEngine = MlKitTranslationEngine()
    private var audio: AudioSubtitlePipeline? = null
    private var audioLoadJob: Job? = null

    private var wantOcr = false
    private var wantAudio = false
    private var released = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // El usuario detuvo la proyección (chip de la barra de estado, bloqueo, etc.).
            Log.i(TAG, "MediaProjection detenida por el sistema/usuario")
            mainHandler.post { stopEverything() }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            mainHandler.post { capturer?.onDisplayChanged() }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (!isVisible) mainHandler.post { ocr?.clear() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_UPDATE_MODES -> {
                if (projection == null) {
                    stopSelf()
                } else {
                    applyModes(
                        intent.getBooleanExtra(EXTRA_OCR, wantOcr),
                        intent.getBooleanExtra(EXTRA_AUDIO, wantAudio)
                    )
                }
            }
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_SCAN_NOW -> if (!AppState.paused.value) ocr?.onScrollSettled()
            ACTION_STOP -> stopEverything()
            else -> if (projection == null) stopSelf()
        }
        // Sin token de MediaProjection no tiene sentido que el sistema nos recree.
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ inicio

    private fun handleStart(intent: Intent) {
        // 1. startForeground ANTES de getMediaProjection (obligatorio en Android 10+ / 14+).
        startForegroundCompat()

        if (projection == null) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (resultCode != Activity.RESULT_OK || data == null) {
                Log.e(TAG, "Sin consentimiento de MediaProjection")
                stopEverything()
                return
            }
            val mpm = systemService<MediaProjectionManager>()
            val mp = try {
                mpm.getMediaProjection(resultCode, data)
            } catch (e: Exception) {
                Log.e(TAG, "getMediaProjection falló", e)
                null
            }
            if (mp == null) {
                toast("No se pudo iniciar la captura")
                stopEverything()
                return
            }
            // 2. Registrar el callback ANTES de crear el VirtualDisplay (Android 14+).
            mp.registerCallback(projectionCallback, mainHandler)
            projection = mp
        }

        AppState.serviceRunning.value = true
        released = false

        bubble = bubble ?: ControlBubble(
            this, prefs,
            onTogglePause = { togglePause() },
            onScanNow = { if (!AppState.paused.value) ocr?.onScrollSettled() },
            onClose = { stopEverything() }
        ).also { it.attach(); it.setPaused(AppState.paused.value) }

        scope.launch { translator.ensureModel() }

        applyModes(
            intent.getBooleanExtra(EXTRA_OCR, false),
            intent.getBooleanExtra(EXTRA_AUDIO, false)
        )
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground falló", e)
        }
    }

    // ------------------------------------------------------------------ modos

    private fun applyModes(ocrOn: Boolean, audioOn: Boolean) {
        wantOcr = ocrOn
        wantAudio = audioOn
        if (!ocrOn && !audioOn) {
            stopEverything()
            return
        }
        if (ocrOn) enableOcr() else disableOcr()
        if (audioOn) enableAudio() else disableAudio()
        updateNotification()
    }

    private fun enableOcr() {
        if (ocr != null) return
        val mp = projection ?: return
        if (!PermissionUtils.canDrawOverlays(this)) {
            toast("Falta el permiso de superposición")
            return
        }
        val cap = capturer ?: ScreenCapturer(this, mp).also {
            try {
                it.start()
            } catch (e: SecurityException) {
                // Android 14+: el token ya creó un VirtualDisplay (no puede reutilizarse).
                Log.e(TAG, "createVirtualDisplay rechazado", e)
                toast("Vuelve a iniciar el servicio para activar el Modo 1")
                it.release()
                return
            }
            capturer = it
        }
        val overlay = translationOverlay ?: TranslationOverlay(this).also {
            it.attach()
            translationOverlay = it
        }
        val controller = ScrollOcrController(
            scope = scope,
            capturer = cap,
            overlay = overlay,
            quick = quickEngine,
            preciseProvider = { obtainLlm { } }
        ) { hide ->
            overlay.setHidden(hide)
            subtitleOverlay?.setHiddenForCapture(hide)
            bubble?.setHiddenForCapture(hide)
        }
        ocr = controller
        ocrEventsJob = scope.launch {
            ScrollEventBus.events.collect { signal ->
                if (AppState.paused.value) return@collect
                when (signal) {
                    ScrollSignal.STARTED, ScrollSignal.WINDOW_CHANGED -> controller.onScrollStarted()
                    ScrollSignal.SETTLED -> controller.onScrollSettled()
                }
            }
        }
        AppState.ocrActive.value = true
        if (!PermissionUtils.isAccessibilityEnabled(this)) {
            toast("Activa el servicio de accesibilidad o usa el botón ⟳ de la burbuja")
        }
    }

    private fun disableOcr() {
        ocrEventsJob?.cancel()
        ocrEventsJob = null
        ocr?.release()
        ocr = null
        translationOverlay?.detach()
        translationOverlay = null
        // El ScreenCapturer se conserva: en Android 14+ no se puede crear otro VirtualDisplay.
        AppState.ocrActive.value = false
    }

    private fun enableAudio() {
        if (audio != null || audioLoadJob?.isActive == true) return
        val mp = projection ?: return
        if (!PermissionUtils.hasRecordAudio(this)) {
            toast("Falta el permiso de audio")
            wantAudio = false
            return
        }
        val model = ModelStore.whisper(this).find()
        if (model == null) {
            toast("No hay modelo de Whisper (.bin). Elígelo en la app.")
            wantAudio = false
            return
        }
        val subs = subtitleOverlay ?: SubtitleOverlay(this, prefs).also {
            it.attach()
            subtitleOverlay = it
        }
        subs.setInfo("Cargando Whisper (${model.displayName})…")
        AppState.audioActive.value = true

        audioLoadJob = scope.launch {
            // NonCancellable: si se cancela durante la carga, el motor se libera abajo (sin fugas nativas).
            val loaded = whisper ?: withContext(NonCancellable) {
                WhisperEngine.load(model.file, model.displayName)
            }
            if (loaded == null) {
                subs.setInfo("No se pudo cargar el modelo de Whisper")
                AppState.lastMessage.value = "Modelo de Whisper inválido o sin memoria suficiente"
                AppState.audioActive.value = false
                wantAudio = false
                return@launch
            }
            if (!isActive || !wantAudio || released) {
                if (loaded !== whisper) closeEngineAsync(loaded)
                return@launch
            }
            whisper = loaded

            // Modo precisión: traductor LLM con contexto (si hay un .gguf disponible).
            val preciseMode = prefs.precisionMode
            val llmEngine = if (preciseMode) obtainLlm { subs.setInfo(it) } else null
            if (!isActive || !wantAudio || released) return@launch

            // VAD: Silero (red neuronal) o energía, según ajustes.
            val detector: SpeechDetector = if (prefs.useSileroVad) {
                withContext(Dispatchers.IO) { SileroSpeechDetector.create(this@TranslatorForegroundService) }
                    ?: RmsSpeechDetector().also { toast("Silero VAD no disponible: se usa VAD por energía") }
            } else {
                RmsSpeechDetector()
            }
            val vad = VadConfig(
                threshold = prefs.vadThreshold,
                pauseMs = prefs.vadPauseMs,
                maxSegmentMs = if (preciseMode) 6000 else 5000
            )

            val pipeline = AudioSubtitlePipeline(
                scope = scope,
                projection = mp,
                detector = detector,
                vadConfig = vad,
                asr = loaded,
                quick = quickEngine,
                precise = llmEngine,
                subtitles = subs,
                preciseAsr = preciseMode,
                hideSounds = prefs.hideSounds,
                ignoreBabble = prefs.ignoreBabble,
                onWarning = { toast(it) }
            ) { msg ->
                toast(msg)
                disableAudio()
                updateNotification()
            }
            if (startPipeline(pipeline)) {
                audio = pipeline
                subs.setInfo(
                    "Escuchando · ${loaded.name} · ${detector.name}" +
                        (llmEngine?.let { " · ${it.name}" } ?: "")
                )
            } else {
                pipeline.stop()
                disableAudio()
            }
        }
    }

    /**
     * Carga (una sola vez) el traductor LLM compartido por subtítulos y OCR.
     * Devuelve null si el modo precisión está apagado o no hay modelo .gguf.
     */
    private suspend fun obtainLlm(onInfo: (String) -> Unit): LlmTranslationEngine? = llmMutex.withLock {
        if (!prefs.precisionMode || released) return@withLock null
        llm?.let { return@withLock it }
        val model = ModelStore.translator(this).find()
        if (model == null) {
            if (!warnedNoLlm) toast("Modo precisión sin modelo .gguf: se usa la traducción rápida")
            warnedNoLlm = true
            return@withLock null
        }
        onInfo("Cargando traductor preciso (${model.displayName})…")
        val engine = withContext(NonCancellable) {
            LlmTranslationEngine.load(model.file, model.displayName, prefs.llmContextLines)
        }
        if (engine == null) {
            toast("No se pudo cargar ${model.displayName} (¿memoria insuficiente?)")
            return@withLock null
        }
        if (released) {
            closeLlmAsync(engine)
            return@withLock null
        }
        llm = engine
        engine
    }

    @SuppressLint("MissingPermission")
    private fun startPipeline(pipeline: AudioSubtitlePipeline): Boolean {
        if (!PermissionUtils.hasRecordAudio(this)) return false
        pipeline.start()
        return true
    }

    private fun disableAudio() {
        audioLoadJob?.cancel()
        audioLoadJob = null
        audio?.stop()
        audio = null
        subtitleOverlay?.detach()
        subtitleOverlay = null
        releaseWhisperAsync()
        AppState.audioActive.value = false
    }

    private fun releaseWhisperAsync() {
        val engine = whisper ?: return
        whisper = null
        closeEngineAsync(engine)
    }

    private fun closeLlmAsync(engine: LlmTranslationEngine) {
        engine.abort()
        (application as JpLiveApp).appScope.launch(Dispatchers.IO) { engine.close() }
    }

    private fun closeEngineAsync(engine: WhisperEngine) {
        engine.abort()
        (application as JpLiveApp).appScope.launch(Dispatchers.IO) { engine.close() }
    }

    // ------------------------------------------------------------------ pausa / parada

    private fun togglePause() {
        val paused = !AppState.paused.value
        AppState.paused.value = paused
        bubble?.setPaused(paused)
        if (paused) {
            ocr?.clear()
            subtitleOverlay?.clear()
        }
        updateNotification()
    }

    private fun stopEverything() {
        if (released) {
            stopSelf()
            return
        }
        released = true
        disableOcr()
        disableAudio()
        llm?.let { closeLlmAsync(it) }
        llm = null
        capturer?.release()
        capturer = null
        bubble?.detach()
        bubble = null

        projection?.let { mp ->
            try {
                mp.unregisterCallback(projectionCallback)
                mp.stop()
            } catch (e: Exception) {
                Log.w(TAG, "projection.stop", e)
            }
        }
        projection = null

        AppState.paused.value = false
        AppState.serviceRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotación: las coordenadas antiguas ya no sirven.
        ocr?.clear()
        capturer?.onDisplayChanged()
    }

    override fun onDestroy() {
        stopEverything()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notificación

    private fun buildNotification(): Notification {
        val paused = AppState.paused.value
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this, 1, Intent(this, TranslatorForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, TranslatorForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val modes = buildList {
            if (wantOcr) add("Pantalla")
            if (wantAudio) add("Subtítulos")
        }.joinToString(" + ").ifEmpty { "Iniciando…" }

        return Notification.Builder(this, JpLiveApp.NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(if (paused) getString(R.string.notif_paused) + " · " + modes else modes)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(if (paused) R.string.action_resume else R.string.action_pause),
                    pauseIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(null, getString(R.string.action_stop), stopIntent).build()
            )
            .build()
    }

    private fun updateNotification() {
        if (released) return
        if (!PermissionUtils.hasNotifications(this)) return
        systemService<NotificationManager>().notify(NOTIF_ID, buildNotification())
    }

    private fun toast(msg: String) {
        mainHandler.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "JPLiveService"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.jplive.translator.START"
        const val ACTION_UPDATE_MODES = "com.jplive.translator.UPDATE_MODES"
        const val ACTION_TOGGLE_PAUSE = "com.jplive.translator.TOGGLE_PAUSE"
        const val ACTION_SCAN_NOW = "com.jplive.translator.SCAN_NOW"
        const val ACTION_STOP = "com.jplive.translator.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_OCR = "mode_ocr"
        const val EXTRA_AUDIO = "mode_audio"

        fun start(context: Context, resultCode: Int, data: Intent, ocr: Boolean, audio: Boolean) {
            val i = Intent(context, TranslatorForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_OCR, ocr)
                .putExtra(EXTRA_AUDIO, audio)
            context.startForegroundService(i)
        }

        fun updateModes(context: Context, ocr: Boolean, audio: Boolean) {
            context.startService(
                Intent(context, TranslatorForegroundService::class.java)
                    .setAction(ACTION_UPDATE_MODES)
                    .putExtra(EXTRA_OCR, ocr)
                    .putExtra(EXTRA_AUDIO, audio)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, TranslatorForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
