package com.jplive.translator.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.jplive.translator.util.ScreenMetrics
import com.jplive.translator.util.ScreenSize

/**
 * Captura de pantalla con un único VirtualDisplay + ImageReader.
 *
 * Android 14+ solo permite UN createVirtualDisplay() por cada token de
 * MediaProjection, así que el VirtualDisplay se crea una vez y se mantiene
 * vivo; ante rotaciones se usa resize() + setSurface() con un ImageReader nuevo.
 *
 * El listener siempre conserva el último frame (cerrando el anterior) para que
 * la cola de buffers nunca se llene y bloquee al productor.
 */
class ScreenCapturer(
    private val context: Context,
    private val projection: MediaProjection
) {
    private val thread = HandlerThread("JPLive-ScreenCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val lock = Any()

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var latest: Image? = null
    private var size: ScreenSize? = null
    @Volatile private var released = false

    val currentSize: ScreenSize? get() = size

    /** Crea el VirtualDisplay. Debe llamarse DESPUÉS de registrar MediaProjection.Callback. */
    fun start() {
        if (virtualDisplay != null || released) return
        val s = ScreenMetrics.real(context)
        val reader = newReader(s)
        imageReader = reader
        size = s
        virtualDisplay = projection.createVirtualDisplay(
            "JPLive-OCR",
            s.width, s.height, s.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    /** Ajusta el tamaño tras una rotación o cambio de resolución. */
    fun onDisplayChanged() {
        if (released) return
        val vd = virtualDisplay ?: return
        val s = ScreenMetrics.real(context)
        if (s == size) return
        val newReader = newReader(s)
        val oldReader: ImageReader?
        synchronized(lock) {
            latest?.close()
            latest = null
            oldReader = imageReader
            imageReader = newReader
            size = s
        }
        vd.resize(s.width, s.height, s.densityDpi)
        vd.surface = newReader.surface
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
    }

    private fun newReader(s: ScreenSize): ImageReader =
        ImageReader.newInstance(s.width, s.height, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ reader ->
                val img = try {
                    reader.acquireLatestImage()
                } catch (e: IllegalStateException) {
                    null
                } ?: return@setOnImageAvailableListener
                synchronized(lock) {
                    if (released || reader !== imageReader) {
                        img.close()
                    } else {
                        latest?.close()
                        latest = img
                    }
                }
            }, handler)
        }

    /**
     * Devuelve una copia del último frame como Bitmap ARGB_8888.
     * El llamador es responsable de hacer Bitmap.recycle().
     */
    fun captureBitmap(): Bitmap? = synchronized(lock) {
        val img = latest ?: return null
        try {
            imageToBitmap(img)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo convertir el frame", e)
            null
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride

        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded

        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    fun release() {
        if (released) return
        released = true
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.w(TAG, "release VirtualDisplay", e)
        }
        virtualDisplay = null
        synchronized(lock) {
            latest?.close()
            latest = null
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
            imageReader = null
        }
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "ScreenCapturer"
    }
}
