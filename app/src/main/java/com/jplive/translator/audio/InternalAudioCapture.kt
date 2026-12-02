package com.jplive.translator.audio

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Captura del audio interno (lo que suena en el móvil) reutilizando el mismo
 * MediaProjection de la captura de pantalla. PCM 16-bit, 16 kHz, mono.
 * No usa el micrófono: sin eco ni ruido ambiente.
 *
 * Nota: las apps que declaran allowAudioPlaybackCapture="false" (algunas de
 * streaming con DRM) no se pueden capturar; Android entrega silencio.
 */
class InternalAudioCapture(private val projection: MediaProjection) {

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun createRecord(): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(VoiceSegmenter.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            VoiceSegmenter.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = maxOf(minBuf, VoiceSegmenter.SAMPLE_RATE * 2) // ≥ 1 s de margen

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    /**
     * Bucle bloqueante de lectura. Ejecutar en Dispatchers.IO.
     * Libera AudioRecord siempre (también al cancelar la corrutina).
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    suspend fun run(onFrames: (ShortArray, Int) -> Unit) {
        val record = createRecord()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord no se pudo inicializar")
        }
        val buffer = ShortArray(VoiceSegmenter.FRAME_SAMPLES * 5) // 100 ms por lectura
        try {
            record.startRecording()
            while (currentCoroutineContext().isActive) {
                val n = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    onFrames(buffer, n)
                } else if (n < 0) {
                    Log.w(TAG, "AudioRecord.read error $n")
                    break
                }
            }
        } finally {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "stop()", e)
            }
            record.release()
        }
    }

    private companion object {
        const val TAG = "InternalAudioCapture"
    }
}
