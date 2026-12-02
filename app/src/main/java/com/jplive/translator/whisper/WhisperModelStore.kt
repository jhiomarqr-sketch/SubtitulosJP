package com.jplive.translator.whisper

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Gestión del archivo de modelo de Whisper (.bin ggml) en almacenamiento local.
 *
 * Ubicaciones aceptadas (por orden de prioridad):
 *  1. Almacenamiento interno de la app: files/models/whisper-model.bin
 *     (se crea al elegir un .bin con el botón "Elegir").
 *  2. Carpeta accesible por USB/adb:
 *     /sdcard/Android/data/com.jplive.translator/files/models/ggml-small-q5_1.bin
 *     (o cualquier otro ggml-*.bin en esa carpeta).
 */
class WhisperModelStore(private val context: Context) {

    data class ModelInfo(val file: File, val displayName: String, val sizeMb: Long)

    private val internalDir = File(context.filesDir, "models")
    private val internalFile = File(internalDir, INTERNAL_NAME)
    private val nameFile = File(internalDir, "whisper-model.name")

    val externalDir: File? get() = context.getExternalFilesDir("models")

    fun find(): ModelInfo? {
        if (isValidModel(internalFile)) {
            val name = runCatching { nameFile.readText().trim() }.getOrNull().orEmpty()
            return info(internalFile, name.ifEmpty { INTERNAL_NAME })
        }
        val ext = externalDir ?: return null
        val preferred = File(ext, PREFERRED_NAME)
        if (isValidModel(preferred)) return info(preferred, preferred.name)
        val any = ext.listFiles { f -> f.isFile && f.name.endsWith(".bin") }
            ?.sortedByDescending { it.length() }
            ?.firstOrNull { isValidModel(it) }
        return any?.let { info(it, it.name) }
    }

    /** Copia el .bin elegido con el selector de archivos al almacenamiento interno. */
    suspend fun importFrom(uri: Uri): Result<ModelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            internalDir.mkdirs()
            val displayName = queryName(uri) ?: "modelo.bin"
            val tmp = File(internalDir, "$INTERNAL_NAME.tmp")
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "No se pudo abrir el archivo" }
                tmp.outputStream().buffered(1 shl 20).use { out -> input.copyTo(out, 1 shl 20) }
            }
            if (!isValidModel(tmp)) {
                tmp.delete()
                error("El archivo no es un modelo ggml de whisper.cpp válido")
            }
            if (internalFile.exists()) internalFile.delete()
            check(tmp.renameTo(internalFile)) { "No se pudo guardar el modelo" }
            nameFile.writeText(displayName)
            info(internalFile, displayName)
        }
    }

    private fun queryName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun info(f: File, name: String) = ModelInfo(f, name, f.length() / (1024 * 1024))

    companion object {
        const val PREFERRED_NAME = "ggml-small-q5_1.bin"
        private const val INTERNAL_NAME = "whisper-model.bin"
        private const val GGML_MAGIC = 0x67676d6c // "ggml" en little-endian
        private const val MIN_SIZE = 10L * 1024 * 1024

        fun isValidModel(f: File): Boolean {
            if (!f.isFile || f.length() < MIN_SIZE) return false
            return try {
                RandomAccessFile(f, "r").use { raf ->
                    val b = ByteArray(4)
                    raf.readFully(b)
                    val magic = (b[0].toInt() and 0xFF) or
                        ((b[1].toInt() and 0xFF) shl 8) or
                        ((b[2].toInt() and 0xFF) shl 16) or
                        ((b[3].toInt() and 0xFF) shl 24)
                    magic == GGML_MAGIC
                }
            } catch (e: Exception) {
                false
            }
        }
    }
}
