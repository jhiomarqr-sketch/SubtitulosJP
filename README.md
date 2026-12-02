# JP Precision Translator

Traductor **japonés → español** 100 % local y gratuito para Android 10+ (minSdk 29, targetSdk 35), centrado en la **máxima precisión**.

- **Subtítulos de audio interno:** AudioPlaybackCapture (16 kHz mono, sin micrófono) → **Silero VAD** (pausa configurable, pre/post-roll, une frases cortas) → **ASR** (whisper.cpp con el modelo que elijas) → traducción **rápida** (ML Kit, al instante) → traducción **precisa** (LLM local con las 2–3 frases anteriores como contexto) que sustituye a la rápida.
- **OCR al deslizar:** accesibilidad (debounce 350 ms) → ML Kit OCR japonés → limpieza → **agrupación de líneas/párrafos partidos** → traducción rápida → refinado preciso bloque a bloque.
- Interfaces modulares: `AsrEngine`, `TranslationEngine`, `SpeechDetector` + `VadSegmenter`.
- Un solo `ForegroundService` (`mediaProjection`) para ambos modos, más una burbuja flotante.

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
3. Abre la carpeta del proyecto (*File → Open*) y deja que Gradle sincronice (descarga Gradle 8.9 y las dependencias).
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

## Modelos: dónde ponerlos y cuáles probar

Hay dos formas de añadir modelos:
- **Desde la app:** botón **Modelos** → *Importar archivo…* (el archivo se copia al almacenamiento interno y luego puedes borrar el de *Descargas*).
- **Por USB/adb:** copia los archivos a `/sdcard/Android/data/com.jplive.translator/files/models/`.

Puedes tener varios y elegir cuál usar en el mismo diálogo **Modelos**.

**Voz (Whisper, `.bin`)**, del repositorio `ggerganov/whisper.cpp` de Hugging Face, salvo kotoba:
| Modelo | Tamaño | Notas |
|---|---|---|
| `ggml-small-q5_1.bin` | 190 MB | rápido, precisión media |
| `ggml-kotoba-whisper-v2.0-q5_0.bin` (repo `kotoba-tech/kotoba-whisper-v2.0-ggml`) | ~540 MB | especializado en japonés, decodifica rápido |
| `ggml-large-v3-turbo-q5_0.bin` | 574 MB | el más preciso; más lento |

**Traductor preciso (LLM, `.gguf`)**:
| Modelo | Tamaño | Contexto de frases previas |
|---|---|---|
| `translategemma-4b-it-Q4_K_M.gguf` (repo `42ailab/TranslateGemma-4B-GGUF`) | 2,5 GB | no (usa la plantilla oficial de traducción) |
| Qwen2.5 1.5B / 3B Instruct `q4_k_m.gguf` (repos `Qwen/Qwen2.5-*-Instruct-GGUF`) | 1–2 GB | sí |
| Gemma 3 4B IT `Q4_K_M.gguf` | 2,5 GB | sí |

## Cómo comparar la precisión entre modelos

1. Activa **"Mostrar tiempos en cada subtítulo"**. Debajo de cada frase verás la duración del audio y los tiempos de ASR, de la traducción rápida y de la precisa.
2. Elige un video japonés con subtítulos en español conocidos y reproduce **el mismo fragmento** con cada combinación (Modelos → elegir → desactivar y activar el Modo 2).
3. Compara la línea japonesa (¿Whisper entendió bien?) y la española (¿se mantiene el sentido?).
4. Ajusta el VAD: si corta frases a la mitad, **sube la pausa** (600–700 ms). Si mezcla frases de personajes distintos, bájala (400 ms). Si la música genera subtítulos fantasma, **sube el umbral** (0,6–0,7).
5. Regla práctica: si el tiempo de ASR + traducción precisa supera la duración del audio de forma constante, los subtítulos se irán atrasando. En ese caso usa un modelo más ligero.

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
