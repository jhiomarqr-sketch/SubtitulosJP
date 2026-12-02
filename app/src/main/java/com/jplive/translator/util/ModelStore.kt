package com.jplive.translator.util

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Biblioteca de modelos locales de un tipo (Whisper .bin o traductor .gguf).
 * Se pueden tener VARIOS y elegir cuál usar, para comparar precisión y velocidad.
 *
 * Ubicaciones:
 *  1. Almacenamiento interno de la app (al importar con el botón de la app).
 *  2. Carpeta accesible por USB/adb:
 *     /sdcard/Android/data/com.jplive.translator/files/models/
 */
class ModelStore(private val context: Context, private val spec: Spec) {

    data class Spec(
        val key: String,
        val extension: String,
        val preferredName: String,
        val legacyInternalName: String,
        val magic: Int,
        val minSizeBytes: Long
    )

    data class ModelInfo(val file: File, val displayName: String, val sizeMb: Long, val internal: Boolean)

    private val internalDir = File(context.filesDir, "models")
    private val sp = context.getSharedPreferences("jplive_models", Context.MODE_PRIVATE)

    val externalDir: File? get() = context.getExternalFilesDir("models")

    /** Todos los modelos válidos encontrados, los más grandes primero. */
    fun list(): List<ModelInfo> {
        val out = ArrayList<ModelInfo>()
        internalDir.listFiles { f -> f.isFile && f.name.endsWith(spec.extension) }?.forEach { f ->
            if (isValid(f)) out += info(f, displayNameOf(f), internal = true)
        }
        externalDir?.listFiles { f -> f.isFile && f.name.endsWith(spec.extension) }?.forEach { f ->
            if (isValid(f)) out += info(f, f.name, internal = false)
        }
        return out.sortedByDescending { it.sizeMb }
    }

    /** Modelo seleccionado (o el preferido / el primero disponible). */
    fun find(): ModelInfo? {
        val all = list()
        if (all.isEmpty()) return null
        val selected = sp.getString(spec.key, null)
        return all.firstOrNull { it.file.absolutePath == selected }
            ?: all.firstOrNull { it.displayName == spec.preferredName }
            ?: all.first()
    }

    fun select(model: ModelInfo) {
        sp.edit().putString(spec.key, model.file.absolutePath).apply()
    }

    /** Borra un modelo importado (solo los del almacenamiento interno). */
    fun delete(model: ModelInfo): Boolean {
        if (!model.internal) return false
        File(model.file.absolutePath + ".name").delete()
        return model.file.delete()
    }

    /** Copia el archivo elegido al almacenamiento interno y lo deja seleccionado. */
    suspend fun importFrom(uri: Uri): Result<ModelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            internalDir.mkdirs()
            val displayName = queryName(uri) ?: spec.preferredName
            val safe = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(spec.extension)) it else it + spec.extension }
            val target = File(internalDir, safe)
            val tmp = File(internalDir, "$safe.tmp")
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "No se pudo abrir el archivo" }
                tmp.outputStream().buffered(1 shl 20).use { out -> input.copyTo(out, 1 shl 20) }
            }
            if (!isValid(tmp)) {
                tmp.delete()
                error("El archivo no es un modelo ${spec.extension} válido")
            }
            if (target.exists()) target.delete()
            check(tmp.renameTo(target)) { "No se pudo guardar el modelo" }
            File(target.absolutePath + ".name").writeText(displayName)
            info(target, displayName, internal = true).also { select(it) }
        }
    }

    private fun displayNameOf(f: File): String =
        runCatching { File(f.absolutePath + ".name").readText().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: f.name

    private fun queryName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun info(f: File, name: String, internal: Boolean) =
        ModelInfo(f, name, f.length() / (1024 * 1024), internal)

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
            key = "selected_whisper",
            extension = ".bin",
            preferredName = "ggml-small-q5_1.bin",
            legacyInternalName = "whisper-model.bin",
            magic = 0x67676d6c,
            minSizeBytes = 10L * 1024 * 1024
        )

        /** llama.cpp: archivos GGUF (cabecera "GGUF"). */
        val TRANSLATOR = Spec(
            key = "selected_llm",
            extension = ".gguf",
            preferredName = "translategemma-4b-it-Q4_K_M.gguf",
            legacyInternalName = "translator-model.gguf",
            magic = 0x46554747,
            minSizeBytes = 100L * 1024 * 1024
        )

        fun whisper(context: Context) = ModelStore(context, WHISPER)
        fun translator(context: Context) = ModelStore(context, TRANSLATOR)
    }
}
