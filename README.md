# JP Live Translator

Traductor **Japonés → Español** 100 % local para Android 10+ (minSdk 29, targetSdk 35).

- **Modo 1 – Pantalla al deslizar:** AccessibilityService (debounce 350 ms) → MediaProjection/ImageReader → ML Kit OCR japonés → limpieza → ML Kit Translate → capa superpuesta que deja pasar los toques.
- **Modo 2 – Subtítulos de audio interno:** AudioPlaybackCapture (mismo MediaProjection) → VAD RMS adaptativo (frases de 1,5–5 s, corte a ~450 ms de silencio) → whisper.cpp (`language="ja"`) → ML Kit Translate → ventana de subtítulos arrastrable.
- Un solo `ForegroundService` (`mediaProjection`) para ambos modos, más una burbuja flotante (⏸/▶ pausar · ⟳ traducir ahora · ✕ cerrar).

## Estructura

```
JPLiveTranslator/
├── settings.gradle.kts · build.gradle.kts · gradle.properties · gradlew
├── app/build.gradle.kts
└── app/src/main/
    ├── AndroidManifest.xml
    ├── cpp/
    │   ├── CMakeLists.txt
    │   ├── whisper_jni.cpp          ← puente JNI
    │   └── whisper.cpp/             ← whisper.cpp v1.9.6 (MIT) incluido
    ├── java/com/jplive/translator/
    │   ├── JpLiveApp.kt
    │   ├── audio/      InternalAudioCapture · VoiceSegmenter · AudioSubtitlePipeline
    │   ├── ocr/        ScreenCapturer · ScrollOcrController · TextCleaner
    │   ├── overlay/    TranslationOverlay · SubtitleOverlay · ControlBubble · OverlayParams
    │   ├── service/    TranslatorForegroundService · ScrollAccessibilityService
    │   ├── translate/  TranslatorManager
    │   ├── whisper/    WhisperNative · WhisperEngine · WhisperModelStore
    │   ├── ui/         MainActivity
    │   └── util/       AppState · Prefs · PermissionUtils · ScreenMetrics · ContextExt
    └── res/            layouts, temas Material 3, config de accesibilidad, iconos
```

## Compilar el APK

1. Instala **Android Studio** (Ladybug 2024.2 o superior) con JDK 17.
2. En *SDK Manager → SDK Tools* marca **NDK (Side by side) 27.2.12479018** y **CMake 3.22.1**.
3. Abre la carpeta `JPLiveTranslator` (*File → Open*) y deja que Gradle sincronice (descarga Gradle 8.9 y las dependencias).
4. Compila:
   - Desde Android Studio: *Build → Build App Bundle(s)/APK(s) → Build APK(s)*.
   - O por terminal: `./gradlew assembleRelease` (Windows: `gradlew.bat assembleRelease`).
5. El APK queda en `app/build/outputs/apk/release/app-release.apk` (firmado con la clave debug, instalable directamente).
6. Instala: `adb install -r app/build/outputs/apk/release/app-release.apk`

La primera compilación de whisper.cpp tarda varios minutos. Siempre se compila con `-O3` (también en debug), porque sin optimizar es entre 10 y 20 veces más lento.

> **CPU antigua (Cortex-A53/A73, sin FP16):** si la app se cierra al cargar Whisper, cambia `-DJPLIVE_ARM_FP16=ON` a `OFF` en `app/build.gradle.kts` y vuelve a compilar.

## Dónde poner el modelo de Whisper

Descarga `ggml-small-q5_1.bin` (~190 MB) desde el repositorio `ggerganov/whisper.cpp` en Hugging Face (o `ggml-base-q5_1.bin`, ~60 MB, si tu móvil es de gama media o baja).

**Opción A, recomendada:** copia el `.bin` a *Descargas* del móvil, abre la app, pulsa **Elegir** en "3b. Modelo Whisper" y selecciónalo. La app lo copia a su almacenamiento interno (`/data/data/com.jplive.translator/files/models/whisper-model.bin`).

**Opción B, por USB/adb:** abre la app una vez y luego ejecuta:

```bash
adb shell mkdir -p /sdcard/Android/data/com.jplive.translator/files/models
adb push ggml-small-q5_1.bin /sdcard/Android/data/com.jplive.translator/files/models/
```

La app detecta automáticamente `ggml-small-q5_1.bin` (o cualquier `.bin` válido) en esa carpeta.

## Traductor de alta precisión (opcional, recomendado)

El **Modo precisión** usa **TranslateGemma 4B**, el modelo de traducción abierto de Google, ejecutado en el móvil con llama.cpp. También hace que Whisper sea más exhaustivo (ventana de audio completa, búsqueda por haces y frases de hasta 8 s).

1. Descarga `translategemma-4b-it-Q4_K_M.gguf` (~2,5 GB) desde el repositorio `42ailab/TranslateGemma-4B-GGUF` de Hugging Face.
2. En la app pulsa **Elegir** en "3c. Traductor preciso" y selecciónalo.
3. Activa **Modo precisión**.

En los subtítulos aparece primero la traducción rápida (gris y en cursiva). Unos segundos después se sustituye por la traducción precisa (blanca).

## Primer uso

1. **Mostrar sobre otras apps:** pulsa Conceder y activa el permiso.
2. **Accesibilidad:** pulsa Abrir → *JP Live Translator · detección de scroll* → Activar.
   En Android 13 o superior, con el APK instalado fuera de Play Store, primero ve a *Ajustes → Apps → JP Live Translator → ⋮ → Permitir ajustes restringidos*.
3. **Modelo JA → ES:** se descarga solo al abrir la app (~30 MB por idioma, una única vez; después funciona sin conexión).
4. **Audio y notificaciones:** concédelos. Android exige `RECORD_AUDIO` para capturar audio interno, pero el micrófono no se usa.
5. Activa el Modo 1, el Modo 2 o ambos y acepta el diálogo de captura (en Android 14+ se fuerza "pantalla completa").

## Notas técnicas

- **Toques a través de la capa:** desde Android 12 el sistema bloquea los toques que atraviesan una ventana superpuesta de otra app si es casi opaca. Por eso la capa de traducciones usa el alfa máximo permitido (`InputManager.maximumObscuringOpacityForTouch`, normalmente 0,8). Así el scroll sigue llegando a la app de debajo.
- **Android 14/15:** cada consentimiento de MediaProjection permite un solo `createVirtualDisplay()`. El VirtualDisplay se crea una vez, se reutiliza y se redimensiona con `resize()` + `setSurface()` al girar la pantalla. `MediaProjection.Callback` se registra antes de crearlo, y `onStop()` libera todo (`ImageReader`, `AudioRecord`, motor de Whisper y ventanas).
- **Memoria:** cada `Bitmap` se recicla después del OCR (en un bloque `NonCancellable` para que ML Kit nunca lea un bitmap reciclado). El `ImageReader` conserva solo el último frame y la cola de segmentos de audio descarta los más antiguos si el móvil no da abasto, para no acumular retraso.
- **Apps que no emiten eventos de scroll** (algunos juegos, Flutter o lectores en canvas): usa el botón ⟳ de la burbuja para traducir la pantalla en ese momento.
- **Audio protegido:** las apps que bloquean la captura (`allowAudioPlaybackCapture=false`, p. ej. algunas plataformas de streaming con DRM) entregan silencio. Es una restricción de Android.
- **Latencia del Modo 2:** depende mucho del procesador. `small-q5_1` es el más preciso; si los subtítulos llegan tarde en tu móvil, usa `base-q5_1`, que es unas 3 veces más rápido.
