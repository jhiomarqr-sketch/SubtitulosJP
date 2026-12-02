package com.jplive.translator.ui

import com.jplive.translator.util.systemService
import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.jplive.translator.R
import com.jplive.translator.service.TranslatorForegroundService
import com.jplive.translator.translate.TranslatorManager
import com.jplive.translator.translate.TranslatorManager.ModelState
import com.jplive.translator.util.AppState
import com.jplive.translator.util.PermissionUtils
import com.jplive.translator.util.Prefs
import com.jplive.translator.util.ModelStore
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = MainScope()
    private val translator = TranslatorManager.get()
    private lateinit var prefs: Prefs
    private lateinit var modelStore: ModelStore
    private lateinit var llmStore: ModelStore

    private lateinit var statusOverlay: TextView
    private lateinit var statusAccessibility: TextView
    private lateinit var statusMlKit: TextView
    private lateinit var labelMlKit: TextView
    private lateinit var statusWhisper: TextView
    private lateinit var labelWhisper: TextView
    private lateinit var statusAudio: TextView
    private lateinit var switchOcr: CompoundButton
    private lateinit var switchAudio: CompoundButton
    private lateinit var switchJpLine: CompoundButton
    private lateinit var textStatus: TextView
    private lateinit var btnWhisper: Button
    private lateinit var statusLlm: TextView
    private lateinit var labelLlm: TextView
    private lateinit var btnLlm: Button

    /** Evita que los cambios programáticos de los interruptores disparen acciones. */
    private var syncing = false
    private var pendingOcr = false
    private var pendingAudio = false
    private var importing = false
    /** A qué modelo va el archivo elegido en el selector. */
    private var pickingLlm = false

    // ---------------------------------------------------------------- launchers

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                TranslatorForegroundService.start(this, res.resultCode, data, pendingOcr, pendingAudio)
            } else {
                toast("Se canceló el permiso de captura")
                syncSwitches()
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            refreshStatus()
            if (result[Manifest.permission.RECORD_AUDIO] == true && switchAudio.isChecked) {
                onModesChanged()
            } else if (switchAudio.isChecked && !PermissionUtils.hasRecordAudio(this)) {
                toast("Sin permiso de audio no se puede capturar el sonido interno")
                syncSwitches()
            }
        }

    private val modelPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importModel(uri, if (pickingLlm) llmStore else modelStore)
        }

    // ---------------------------------------------------------------- ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        modelStore = ModelStore.whisper(this)
        llmStore = ModelStore.translator(this)

        val root = requireViewById<android.view.View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        statusOverlay = requireViewById(R.id.statusOverlay)
        statusAccessibility = requireViewById(R.id.statusAccessibility)
        statusMlKit = requireViewById(R.id.statusMlKit)
        labelMlKit = requireViewById(R.id.labelMlKit)
        statusWhisper = requireViewById(R.id.statusWhisper)
        labelWhisper = requireViewById(R.id.labelWhisper)
        statusAudio = requireViewById(R.id.statusAudio)
        switchOcr = requireViewById(R.id.switchOcr)
        switchAudio = requireViewById(R.id.switchAudio)
        switchJpLine = requireViewById(R.id.switchJpLine)
        textStatus = requireViewById(R.id.textStatus)
        btnWhisper = requireViewById(R.id.btnWhisper)
        statusLlm = requireViewById(R.id.statusLlm)
        labelLlm = requireViewById(R.id.labelLlm)
        btnLlm = requireViewById(R.id.btnLlm)

        requireViewById<Button>(R.id.btnOverlay).setOnClickListener { openOverlaySettings() }
        requireViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        requireViewById<Button>(R.id.btnMlKit).setOnClickListener {
            uiScope.launch {
                if (!translator.ensureModel()) toast("No se pudo descargar. Revisa la conexión (solo es necesaria una vez).")
            }
        }
        btnWhisper.setOnClickListener {
            if (!importing) showModelDialog(llmModels = false)
        }
        btnLlm.setOnClickListener {
            if (!importing) showModelDialog(llmModels = true)
        }
        setupTuning()
        setupBridge()
        val switchPrecision = requireViewById<CompoundButton>(R.id.switchPrecision)
        switchPrecision.isChecked = prefs.precisionMode
        switchPrecision.setOnCheckedChangeListener { _, checked ->
            prefs.precisionMode = checked
            appliesOnRestart()
        }
        requireViewById<Button>(R.id.btnAudio).setOnClickListener { requestRuntimePermissions() }
        requireViewById<Button>(R.id.btnStop).setOnClickListener {
            if (AppState.serviceRunning.value) TranslatorForegroundService.stop(this)
        }

        switchJpLine.isChecked = prefs.showJapaneseLine
        switchJpLine.setOnCheckedChangeListener { _, checked -> prefs.showJapaneseLine = checked }

        val labelLines = requireViewById<TextView>(R.id.labelLines)
        val seekLines = requireViewById<SeekBar>(R.id.seekLines)
        fun showLines(n: Int) { labelLines.text = "Frases visibles en los subtítulos: $n" }
        seekLines.progress = prefs.subtitleLines.coerceIn(1, 6) - 1
        showLines(seekLines.progress + 1)
        seekLines.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                prefs.subtitleLines = progress + 1
                showLines(progress + 1)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })

        val listener = CompoundButton.OnCheckedChangeListener { _, _ ->
            if (!syncing) onModesChanged()
        }
        switchOcr.setOnCheckedChangeListener(listener)
        switchAudio.setOnCheckedChangeListener(listener)

        uiScope.launch {
            combine(
                AppState.serviceRunning,
                AppState.ocrActive,
                AppState.audioActive,
                AppState.paused
            ) { running, o, a, p -> listOf(running, o, a, p) }
                .collect { syncSwitches() }
        }
        uiScope.launch { translator.state.collect { refreshStatus() } }
        uiScope.launch { AppState.accessibilityConnected.collect { refreshStatus() } }
        uiScope.launch {
            AppState.lastMessage.collect { msg ->
                if (msg != null) {
                    toast(msg)
                    AppState.lastMessage.value = null
                }
            }
        }

        if (!PermissionUtils.hasNotifications(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        uiScope.launch { translator.refreshState() }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- modos

    private fun onModesChanged() {
        val ocrOn = switchOcr.isChecked
        val audioOn = switchAudio.isChecked

        if ((ocrOn || audioOn) && !PermissionUtils.canDrawOverlays(this)) {
            toast("Primero concede el permiso de superposición")
            openOverlaySettings()
            syncSwitches()
            return
        }
        if (audioOn && !PermissionUtils.hasRecordAudio(this)) {
            requestRuntimePermissions()
            return // se reintenta en el callback de permisos
        }
        if (audioOn && modelStore.find() == null) {
            toast("Elige primero el archivo .bin de Whisper")
            syncSwitches()
            return
        }
        if ((ocrOn || audioOn) && !translator.isReady) {
            toast("Descargando el modelo de traducción JA→ES…")
            uiScope.launch { translator.ensureModel() }
        }

        if (AppState.serviceRunning.value) {
            TranslatorForegroundService.updateModes(this, ocrOn, audioOn)
            return
        }
        if (!ocrOn && !audioOn) return

        pendingOcr = ocrOn
        pendingAudio = audioOn
        val mpm = systemService<MediaProjectionManager>()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Fuerza "pantalla completa": las coordenadas del OCR coinciden con la pantalla real.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    private fun syncSwitches() {
        syncing = true
        val running = AppState.serviceRunning.value
        switchOcr.isChecked = running && AppState.ocrActive.value
        switchAudio.isChecked = running && AppState.audioActive.value
        syncing = false
        refreshStatus()
    }

    // ---------------------------------------------------------------- permisos y estado

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    /**
     * Lista los modelos disponibles para elegir cuál usar (comparar precisión/velocidad),
     * importar uno nuevo o borrar el seleccionado.
     */
    private fun showModelDialog(llmModels: Boolean) {
        val store = if (llmModels) llmStore else modelStore
        val models = store.list()
        val current = store.find()
        val labels = models.map { m ->
            (if (m.file == current?.file) "● " else "○ ") + "${m.displayName} (${m.sizeMb} MB)"
        } + listOf("➕ Importar archivo…") + (if (current?.internal == true) listOf("🗑 Borrar el seleccionado") else emptyList())

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (llmModels) "Traductor preciso (.gguf)" else "Modelo de voz Whisper (.bin)")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < models.size -> {
                        store.select(models[which])
                        toast("Seleccionado: ${models[which].displayName}. Se usará al reactivar el modo.")
                        refreshStatus()
                    }
                    which == models.size -> {
                        pickingLlm = llmModels
                        modelPicker.launch(arrayOf("*/*"))
                    }
                    else -> current?.let {
                        if (AppState.serviceRunning.value) {
                            toast("Detén el servicio antes de borrar un modelo")
                        } else {
                            store.delete(it)
                            toast("Borrado: ${it.displayName}")
                            refreshStatus()
                        }
                    }
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    /** Modo 3: puente con la Traducción instantánea de Google Traductor. */
    private fun setupBridge() {
        val sw = requireViewById<CompoundButton>(R.id.switchBridge)
        sw.isChecked = prefs.bridgeEnabled
        sw.setOnCheckedChangeListener { _, checked ->
            if (checked && !PermissionUtils.isAccessibilityEnabled(this)) {
                toast("El Modo 3 necesita el servicio de accesibilidad activado")
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            prefs.bridgeEnabled = checked
            if (checked) {
                toast("Abre Google Traductor → Traducción instantánea → Solo texto → Iniciar. " +
                    "Ponlo en ventana emergente o pantalla dividida.")
            }
        }
        requireViewById<Button>(R.id.btnOpenTranslate).setOnClickListener {
            val i = packageManager.getLaunchIntentForPackage("com.google.android.apps.translate")
            if (i != null) startActivity(i) else toast("Google Traductor no está instalado")
        }
        requireViewById<Button>(R.id.btnBridgeDump).setOnClickListener {
            val dump = AppState.bridgeDump.value
            if (dump.isEmpty()) {
                toast("Aún no se ha leído Google Traductor: activa el Modo 3 y úsalo unos segundos")
            } else {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("diagnostico", dump))
                toast("Diagnóstico copiado: pégalo en el chat con Claude")
            }
        }
    }

    /** Ajustes de precisión/pruebas: VAD, contexto del LLM y tiempos. */
    private fun setupTuning() {
        val silero = requireViewById<CompoundButton>(R.id.switchSilero)
        silero.isChecked = prefs.useSileroVad
        silero.setOnCheckedChangeListener { _, c -> prefs.useSileroVad = c; appliesOnRestart() }

        val sounds = requireViewById<CompoundButton>(R.id.switchHideSounds)
        sounds.isChecked = prefs.hideSounds
        sounds.setOnCheckedChangeListener { _, c -> prefs.hideSounds = c; appliesOnRestart() }

        val babble = requireViewById<CompoundButton>(R.id.switchBabble)
        babble.isChecked = prefs.ignoreBabble
        babble.setOnCheckedChangeListener { _, c -> prefs.ignoreBabble = c; appliesOnRestart() }

        val timings = requireViewById<CompoundButton>(R.id.switchTimings)
        timings.isChecked = prefs.showTimings
        timings.setOnCheckedChangeListener { _, c -> prefs.showTimings = c }

        bindSeek(
            R.id.seekPause, R.id.labelPause, max = 12,
            toProgress = { (prefs.vadPauseMs - 300) / 50 },
            fromProgress = { p -> prefs.vadPauseMs = 300 + p * 50 },
            label = { "Pausa que cierra una frase: ${prefs.vadPauseMs} ms" }
        )
        bindSeek(
            R.id.seekThreshold, R.id.labelThreshold, max = 10,
            toProgress = { Math.round((prefs.vadThreshold - 0.3f) / 0.05f) },
            fromProgress = { p -> prefs.vadThreshold = 0.3f + p * 0.05f },
            label = { String.format(java.util.Locale.US, "Sensibilidad del VAD (umbral): %.2f", prefs.vadThreshold) }
        )
        bindSeek(
            R.id.seekContext, R.id.labelContext, max = 3,
            toProgress = { prefs.llmContextLines },
            fromProgress = { p -> prefs.llmContextLines = p },
            label = { "Frases previas como contexto del traductor: ${prefs.llmContextLines}" }
        )
    }

    private fun bindSeek(
        seekId: Int, labelId: Int, max: Int,
        toProgress: () -> Int, fromProgress: (Int) -> Unit, label: () -> String
    ) {
        val seek = requireViewById<SeekBar>(seekId)
        val text = requireViewById<TextView>(labelId)
        seek.max = max
        seek.progress = toProgress().coerceIn(0, max)
        text.text = label()
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                fromProgress(progress)
                text.text = label()
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) = appliesOnRestart()
        })
    }

    private fun appliesOnRestart() {
        if (AppState.audioActive.value) toast("Se aplicará al reactivar el Modo 2")
    }

    private fun importModel(uri: Uri, store: ModelStore) {
        importing = true
        btnWhisper.isEnabled = false
        btnLlm.isEnabled = false
        val label = if (store === llmStore) labelLlm else labelWhisper
        label.text = "Copiando modelo… (puede tardar unos minutos)"
        uiScope.launch {
            val result = store.importFrom(uri)
            importing = false
            btnWhisper.isEnabled = true
            btnLlm.isEnabled = true
            result.onSuccess { toast("Modelo listo: ${it.displayName}") }
                .onFailure { toast(it.message ?: "No se pudo importar el modelo") }
            refreshStatus()
        }
    }

    private fun refreshStatus() {
        setStatus(statusOverlay, PermissionUtils.canDrawOverlays(this))
        setStatus(statusAccessibility, PermissionUtils.isAccessibilityEnabled(this))
        setStatus(
            statusAudio,
            PermissionUtils.hasRecordAudio(this) && PermissionUtils.hasNotifications(this)
        )

        when (translator.state.value) {
            ModelState.READY -> {
                setStatus(statusMlKit, true)
                labelMlKit.text = "3. Traducción JA → ES (offline, lista)"
            }
            ModelState.DOWNLOADING -> {
                statusMlKit.text = "…"
                statusMlKit.setTextColor(Color.GRAY)
                labelMlKit.text = "3. Descargando modelo JA → ES…"
            }
            ModelState.ERROR -> {
                setStatus(statusMlKit, false)
                labelMlKit.text = "3. Error al descargar JA → ES (reintentar)"
            }
            else -> {
                setStatus(statusMlKit, false)
                labelMlKit.text = "3. Modelo de traducción JA → ES"
            }
        }

        if (!importing) {
            val model = modelStore.find()
            setStatus(statusWhisper, model != null)
            labelWhisper.text = if (model != null) {
                "3b. Whisper: ${model.displayName} (${model.sizeMb} MB)"
            } else {
                "3b. Modelo Whisper (.bin) no encontrado"
            }
            val llmModel = llmStore.find()
            setStatus(statusLlm, llmModel != null)
            labelLlm.text = if (llmModel != null) {
                "3c. Traductor preciso: ${llmModel.displayName} (${llmModel.sizeMb} MB)"
            } else {
                "3c. Traductor preciso (.gguf, opcional)"
            }
        }

        val ext = modelStore.externalDir?.absolutePath ?: "(no disponible)"
        val running = AppState.serviceRunning.value
        textStatus.text = buildString {
            append(if (running) "Servicio: activo" else "Servicio: detenido")
            if (running && AppState.paused.value) append(" (en pausa)")
            append("\n\nTambién puedes copiar el modelo por USB a:\n")
            append(ext).append('/').append(ModelStore.WHISPER.preferredName)
        }
    }

    private fun setStatus(view: TextView, ok: Boolean) {
        view.text = if (ok) "✓" else "✗"
        view.setTextColor(ContextCompat.getColor(this, if (ok) R.color.ok else R.color.bad))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
