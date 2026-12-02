package com.jplive.translator.util

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Gestión de un archivo de modelo local (Whisper .bin o traductor .gguf).
 *
 * Ubicaciones aceptadas (por orden de prioridad):
 *  1. Almacenamiento interno de la app (se crea al pulsar "Elegir").
 *  2. Carpeta accesible por USB/adb:
 *     /sdcard/Android/data/com.jplive.translator/files/models/
 */
class ModelStore(private val context: Context, private val spec: Spec) {

    /** Tipo de modelo: nombre interno, extensión, nombre preferido y "número mágico". */
    data class Spec(
        val internalName: String,
        val extension: String,
        val preferredName: String,
        val magic: Int,
        val minSizeBytes: Long
    )

    data class ModelInfo(val file: File, val displayName: String, val sizeMb: Long)

    private val internalDir = File(context.filesDir, "models")
    private val internalFile = File(internalDir, spec.internalName)
    private val nameFile = File(internalDir, spec.internalName + ".name")

    val externalDir: File? get() = context.getExternalFilesDir("models")

    fun find(): ModelInfo? {
        if (isValid(internalFile)) {
            val name = runCatching { nameFile.readText().trim() }.getOrNull().orEmpty()
            return info(internalFile, name.ifEmpty { spec.internalName })
        }
        val ext = externalDir ?: return null
        val preferred = File(ext, spec.preferredName)
        if (isValid(preferred)) return info(preferred, preferred.name)
        val any = ext.listFiles { f -> f.isFile && f.name.endsWith(spec.extension) }
            ?.sortedByDescending { it.length() }
            ?.firstOrNull { isValid(it) }
        return any?.let { info(it, it.name) }
    }

    /** Copia el archivo elegido con el selector de archivos al almacenamiento interno. */
    suspend fun importFrom(uri: Uri): Result<ModelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            internalDir.mkdirs()
            val displayName = queryName(uri) ?: spec.preferredName
            val tmp = File(internalDir, spec.internalName + ".tmp")
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "No se pudo abrir el archivo" }
                tmp.outputStream().buffered(1 shl 20).use { out -> input.copyTo(out, 1 shl 20) }
            }
            if (!isValid(tmp)) {
                tmp.delete()
                error("El archivo no es un modelo ${spec.extension} válido")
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

    private fun isValid(f: File): Boolean {
        if (!f.isFile || f.length() < spec.minSizeBytes) return false
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val b = ByteArray(4)
                raf.readFully(b)
                val magic = (b[0].toInt() and 0xFF) or
                    ((b[1].toInt() and 0xFF) shl 8) or
                    ((b[2].toInt() and 0xFF) shl 16) or
                    ((b[3].toInt() and 0xFF) shl 24)
                magic == spec.magic
            }
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        /** whisper.cpp: archivos ggml (cabecera "ggml" en little-endian). */
        val WHISPER = Spec(
            internalName = "whisper-model.bin",
            extension = ".bin",
            preferredName = "ggml-small-q5_1.bin",
            magic = 0x67676d6c,
            minSizeBytes = 10L * 1024 * 1024
        )

        /** llama.cpp: archivos GGUF (cabecera "GGUF"). */
        val TRANSLATOR = Spec(
            internalName = "translator-model.gguf",
            extension = ".gguf",
            preferredName = "translategemma-4b-it-Q4_K_M.gguf",
            magic = 0x46554747,
            minSizeBytes = 100L * 1024 * 1024
        )

        fun whisper(context: Context) = ModelStore(context, WHISPER)
        fun translator(context: Context) = ModelStore(context, TRANSLATOR)
    }
}
