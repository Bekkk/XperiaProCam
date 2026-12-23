package com.xperia.iphonecam.photo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.xperia.iphonecam.camera.CapturedFrame
import com.xperia.iphonecam.camera.FrameBundle
import com.xperia.iphonecam.gl.FrameAspect
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * Сохраняет JPEG: опорный ZSL-кадр (резервный путь) или результат PhotoMergeEngine (Pictures/XperiaProCam) с кропом под формат кадра
 * и EXIF-ориентацией. Работает с 8-битным YUV_420_888.
 */
object PhotoSaver {

    fun save(context: Context, bundle: FrameBundle, aspect: FrameAspect): Uri? {
        val frame = bundle.reference ?: bundle.frames.firstOrNull() ?: return null
        val image = frame.image
        require(image.format == ImageFormat.YUV_420_888) { "Unsupported format ${image.format}" }

        val w = image.width
        val h = image.height
        val nv21 = yuv420ToNv21(image)
        val crop = cropRect(w, h, aspect)
        val jpeg = ByteArrayOutputStream().use { out ->
            YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(crop, 95, out)
            out.toByteArray()
        }
        return writeJpeg(context, jpeg, bundle, frame, merged = false)
    }

    /** Сохраняет результат многокадрового слияния (уже обрезан под формат кадра). */
    fun saveMerged(context: Context, bundle: FrameBundle, bitmap: Bitmap): Uri? {
        val frame = bundle.reference ?: bundle.frames.firstOrNull() ?: return null
        val jpeg = ByteArrayOutputStream().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "JPEG encode failed" }
            out.toByteArray()
        }
        return writeJpeg(context, jpeg, bundle, frame, merged = true)
    }

    private fun writeJpeg(context: Context, jpeg: ByteArray, bundle: FrameBundle, frame: CapturedFrame, merged: Boolean): Uri? {
        // EXIF пишем во временный файл, затем копируем в MediaStore
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val tmp = File(dir, "tmp_${System.nanoTime()}.jpg")
        try {
            tmp.writeBytes(jpeg)
            ExifInterface(tmp.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(bundle.lens.sensorOrientation).toString())
                setAttribute(ExifInterface.TAG_MAKE, "Sony")
                setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
                setAttribute(ExifInterface.TAG_SOFTWARE, if (merged) "XperiaProCam HDR" else "XperiaProCam")
                frame.iso.takeIf { it > 0 }?.let { setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                frame.exposureTimeNs.takeIf { it > 0 }?.let {
                    setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString())
                }
                saveAttributes()
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "XPC_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/XperiaProCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: return null
            resolver.openOutputStream(uri)?.use { os -> tmp.inputStream().use { it.copyTo(os) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } finally {
            tmp.delete()
        }
    }

    /** Кроп в координатах сенсора (альбомный буфер) для формата, заданного в портретной ориентации. */
    internal fun cropRect(w: Int, h: Int, aspect: FrameAspect): Rect {
        val portraitRatio = h.toFloat() / w          // ширина/высота кадра после поворота в портрет
        val target = aspect.ratio
        return if (target < portraitRatio) {
            // Сужаем портретную ширину = строки сенсора
            val rows = (w * target).roundToInt().coerceAtMost(h) and 1.inv()
            val top = ((h - rows) / 2) and 1.inv()
            Rect(0, top, w, top + rows)
        } else {
            // Сужаем портретную высоту = столбцы сенсора
            val cols = (h / target).roundToInt().coerceAtMost(w) and 1.inv()
            val left = ((w - cols) / 2) and 1.inv()
            Rect(left, 0, left + cols, h)
        }
    }

    private fun exifOrientation(sensorOrientation: Int): Int = when ((sensorOrientation % 360 + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h * 3 / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        var pos = 0
        for (row in 0 until h) {
            yBuf.position(row * yPlane.rowStride)
            yBuf.get(out, pos, w)
            pos += w
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val cw = w / 2
        val ch = h / 2
        // Быстрый путь: уже NV21 в памяти (pixelStride 2, V и U чередуются)
        val vRow = ByteArray(vPlane.rowStride)
        val uRow = ByteArray(uPlane.rowStride)
        for (row in 0 until ch) {
            val vLen = minOf(vPlane.rowStride, vBuf.capacity() - row * vPlane.rowStride)
            val uLen = minOf(uPlane.rowStride, uBuf.capacity() - row * uPlane.rowStride)
            vBuf.position(row * vPlane.rowStride); vBuf.get(vRow, 0, vLen)
            uBuf.position(row * uPlane.rowStride); uBuf.get(uRow, 0, uLen)
            for (col in 0 until cw) {
                out[pos++] = vRow[col * vPlane.pixelStride]
                out[pos++] = uRow[col * uPlane.pixelStride]
            }
        }
        return out
    }
}
