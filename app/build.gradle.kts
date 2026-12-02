plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jplive.translator"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.jplive.translator"
        minSdk = 29          // Android 10: obligatorio para AudioPlaybackCapture
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        ndk {
            // whisper.cpp solo tiene sentido en ARM64 (NEON/FP16)
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                // Cambia a OFF si tu móvil tiene CPU Cortex-A53/A73 (sin FP16)
                arguments += listOf("-DJPLIVE_ARM_FP16=ON", "-DANDROID_STL=c++_static")
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    // whisper.cpp sin optimizar es 10-20x más lento: siempre -O3
                    arguments += listOf("-DCMAKE_BUILD_TYPE=Release")
                }
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Firma con la clave debug para poder instalar el APK release directamente.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // OCR japonés (modelo incluido en el APK, 100 % offline)
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    // Silero VAD (detector de voz neuronal) con ONNX Runtime
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    // Traducción on-device (el modelo JA/ES se descarga una sola vez, ~30 MB c/u)
    implementation("com.google.mlkit:translate:17.0.3")
}
