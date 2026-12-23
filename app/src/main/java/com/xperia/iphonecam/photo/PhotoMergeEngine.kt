package com.xperia.iphonecam.photo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import com.xperia.iphonecam.camera.CapturedFrame
import com.xperia.iphonecam.camera.FrameBundle
import com.xperia.iphonecam.camera.InputTransfer
import com.xperia.iphonecam.gl.FrameAspect
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Многокадровое слияние HDR / Night (стиль Smart HDR / Deep Fusion, упрощённо):
 *
 *   FrameBundle (YUV_420_888, 8 бит SDR)
 *     → копирование Y/VU с учётом rowStride/pixelStride (Image закрываются вызывающей стороной сразу после)
 *     → TileAligner (CPU): пирамида яркости, тайлы 32 px, поле смещений на каждый кадр
 *     → GPU (EGL pbuffer, GLES 3.x): merge.frag × N в RGBA16F с аддитивным блендингом
 *     → loglum.frag (1/8, mipmap) → photo_finish.frag (локальный tone mapping, кожа, кроп)
 *     → Bitmap RGBA8 → JPEG.
 *
 * Все GL-вызовы выполняются на собственном потоке; контекст создаётся на снимок и освобождается.
 */
class PhotoMergeEngine(private val context: Context) {

    class MergedPhoto(val bitmap: Bitmap, val framesUsed: Int, val framesTotal: Int, val millis: Long)

    private class Plane(val width: Int, val height: Int, val y: ByteBuffer, val vu: ByteBuffer)

    private class Prepared(
        val plane: Plane,
        val gain: Float,
        val field: AlignmentField?,      // null для опорного
    )

    suspend fun process(bundle: FrameBundle, aspect: FrameAspect): MergedPhoto {
        require(bundle.format == ImageFormat.YUV_420_888) { "Merge requires YUV_420_888, got ${bundle.format}" }
        require(bundle.transfer == InputTransfer.SDR_BT709) { "Merge requires 8-bit SDR frames" }
        val ref = bundle.reference ?: bundle.frames.firstOrNull() ?: error("Empty bundle")
        val t0 = System.nanoTime()

        // 1. Копирование (после этого Image можно закрыть) + выравнивание на CPU
        val refExposure = exposureProduct(ref)
        val refPlane = copyPlanes(ref.image)
        val refPyr = TileAligner.buildPyramid(refPlane.y, refPlane.width, refPlane.height)
        val prepared = ArrayList<Prepared>()
        prepared += Prepared(refPlane, 1f, null)
        for (f in bundle.frames) {
            if (f === ref) continue
            if (f.image.width != refPlane.width || f.image.height != refPlane.height) continue
            val gain = (exposureProduct(f) / refExposure).coerceIn(1f / 64f, 64f)
            val plane = copyPlanes(f.image)
            val pyr = TileAligner.buildPyramid(plane.y, plane.width, plane.height, lut = TileAligner.exposureLut(gain))
            val field = TileAligner.align(refPyr, pyr)
            if (field.meanMagnitude() > MAX_MEAN_SHIFT_PX) {
                Log.i(TAG, "Frame skipped: mean shift ${field.meanMagnitude()} px")
                continue
            }
            prepared += Prepared(plane, gain, field)
        }
        val tAlign = System.nanoTime()

        // 2. GPU-слияние и финиш
        val crop = PhotoSaver.cropRect(refPlane.width, refPlane.height, aspect)
        val iso = ref.iso.takeIf { it > 0 } ?: 100
        val bitmap = withContext(glDispatcher) {
            GlMerger(context).use { it.run(prepared, iso, bundle.isNight, crop) }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i(TAG, "Merged ${prepared.size}/${bundle.frames.size} frames: align=${(tAlign - t0) / 1_000_000} ms, total=$ms ms")
        return MergedPhoto(bitmap, prepared.size, bundle.frames.size, ms)
    }

    /** Экспозиционное произведение кадра: время × ISO × post-RAW boost. */
    private fun exposureProduct(f: CapturedFrame): Float {
        val t = f.exposureTimeNs
        val iso = f.iso
        if (t <= 0L || iso <= 0) return 2f.pow(f.evOffset)
        val boost = (f.lensResult.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f
        return (t.toDouble() * iso * boost / 1e9).toFloat()
    }

    /** Y → R8, VU (NV21-порядок) → RG8 в direct-буферах; учитывает rowStride и pixelStride. */
    private fun copyPlanes(image: Image): Plane {
        val w = image.width and 1.inv()
        val h = image.height and 1.inv()
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]

        val y = ByteBuffer.allocateDirect(w * h)
        val ySrc = yP.buffer.duplicate()
        val row = ByteArray(w)
        if (yP.pixelStride == 1) {
            for (r in 0 until h) {
                ySrc.position(r * yP.rowStride); ySrc.get(row, 0, w); y.put(row)
            }
        } else {
            for (r in 0 until h) for (c in 0 until w) y.put(ySrc.get(r * yP.rowStride + c * yP.pixelStride))
        }
        y.flip()

        val cw = w / 2
        val ch = h / 2
        val vu = ByteBuffer.allocateDirect(cw * ch * 2)
        val uSrc = uP.buffer.duplicate()
        val vSrc = vP.buffer.duplicate()
        val vRow = ByteArray(vP.rowStride)
        val uRow = ByteArray(uP.rowStride)
        val out = ByteArray(cw * 2)
        for (r in 0 until ch) {
            val vLen = minOf(vP.rowStride, vSrc.capacity() - r * vP.rowStride)
            val uLen = minOf(uP.rowStride, uSrc.capacity() - r * uP.rowStride)
            vSrc.position(r * vP.rowStride); vSrc.get(vRow, 0, vLen)
            uSrc.position(r * uP.rowStride); uSrc.get(uRow, 0, uLen)
            for (c in 0 until cw) {
                out[2 * c] = vRow[c * vP.pixelStride]
                out[2 * c + 1] = uRow[c * uP.pixelStride]
            }
            vu.put(out)
        }
        vu.flip()
        return Plane(w, h, y, vu)
    }

    /* =========================================================================================
     *  GPU-часть. Каждый экземпляр живёт на glDispatcher и владеет своим EGL-контекстом.
     * ========================================================================================= */
    private class GlMerger(private val context: Context) : AutoCloseable {
        private val display: EGLDisplay
        private val eglContext: EGLContext
        private val surface: EGLSurface
        private val textures = ArrayList<Int>()
        private val framebuffers = ArrayList<Int>()
        private val programs = ArrayList<Int>()
        private var quadVbo = 0

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
            val ver = IntArray(2)
            check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "No ES3 EGL config" }
            eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}" }
            surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
            check(EGL14.eglMakeCurrent(display, surface, surface, eglContext)) { "eglMakeCurrent failed" }
            checkFloatRenderTargets()
        }

        /** RGBA16F как цель рендера с блендингом: ядро ES 3.2 либо EXT_color_buffer_half_float/float. */
        private fun checkFloatRenderTargets() {
            val version = GLES30.glGetString(GLES30.GL_VERSION) ?: ""
            val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
            val es32 = Regex("OpenGL ES (\\d+)\\.(\\d+)").find(version)?.let {
                val (maj, min) = it.destructured
                maj.toInt() > 3 || (maj.toInt() == 3 && min.toInt() >= 2)
            } ?: false
            check(es32 || "GL_EXT_color_buffer_half_float" in ext || "GL_EXT_color_buffer_float" in ext) {
                "Float render targets are not supported ($version)"
            }
        }

        fun run(frames: List<Prepared>, iso: Int, night: Boolean, crop: Rect): Bitmap {
            val w = frames[0].plane.width
            val h = frames[0].plane.height
            val maxTex = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            check(w <= maxTex && h <= maxTex) { "Frame ${w}x$h exceeds GL_MAX_TEXTURE_SIZE $maxTex" }

            val vert = asset("fullscreen.vert")
            val pMerge = program(vert, asset("merge.frag"))
            val pLog = program(vert, asset("loglum.frag"))
            val pFin = program(vert, asset("photo_finish.frag"))
            setupQuad()

            // --- 1. Слияние в аккумулятор RGBA16F ---
            val acc = texture(GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, w, h, null, GLES30.GL_NEAREST)
            val accFbo = framebuffer(acc)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
            GLES30.glUseProgram(pMerge)
            uniform2f(pMerge, "uSize", w.toFloat(), h.toFloat())
            uniform1f(pMerge, "uNoise", max(1f, sqrt(iso / 100f)))

            val refY = texture(GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, w, h, frames[0].plane.y)
            val refVU = texture(GLES30.GL_RG8, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, w / 2, h / 2, frames[0].plane.vu)
            // Заглушка-текстура смещений для опорного прохода (сэмплер должен ссылаться на валидную текстуру)
            val zeroOff = texture(GLES30.GL_RG16F, GLES30.GL_RG, GLES30.GL_FLOAT, 1, 1, floats(floatArrayOf(0f, 0f)))

            for ((i, f) in frames.withIndex()) {
                // Текстуры создаём ДО привязки к юнитам: texture() использует служебный юнит 7
                val altY: Int
                val altVU: Int
                val off: Int
                if (i == 0) {
                    altY = refY; altVU = refVU; off = zeroOff
                } else {
                    altY = texture(GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, w, h, f.plane.y)
                    altVU = texture(GLES30.GL_RG8, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, w / 2, h / 2, f.plane.vu)
                    val fld = f.field!!
                    off = texture(GLES30.GL_RG16F, GLES30.GL_RG, GLES30.GL_FLOAT, fld.tilesX, fld.tilesY, floats(fld.interleaved()))
                }
                GLES30.glUseProgram(pMerge)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, accFbo)
                bind(pMerge, 0, refY, "uRefY")
                bind(pMerge, 1, refVU, "uRefVU")
                bind(pMerge, 2, altY, "uAltY")
                bind(pMerge, 3, altVU, "uAltVU")
                bind(pMerge, 4, off, "uOffsets")
                uniform1i(pMerge, "uIsRef", if (i == 0) 1 else 0)
                uniform1f(pMerge, "uGain", f.gain)
                val fld = f.field
                uniform2f(pMerge, "uTiles", (fld?.tilesX ?: 1).toFloat(), (fld?.tilesY ?: 1).toFloat())
                uniform1f(pMerge, "uTileSize", (fld?.tileSizeFull ?: w).toFloat())
                draw()
                if (i > 0) {
                    GLES30.glFinish()                         // освобождаем память кадра сразу после прохода
                    deleteTextures(altY, altVU, off)
                }
            }
            GLES30.glDisable(GLES30.GL_BLEND)
            checkGl("merge")

            // --- 2. log2-яркость 1/8 + mipmap ---
            val lw = max(1, w / 8)
            val lh = max(1, h / 8)
            val logT = texture(GLES30.GL_R16F, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, lw, lh, null, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            val levels = 1 + (Integer.SIZE - 1 - Integer.numberOfLeadingZeros(max(lw, lh)))
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, logT)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, levels - 1)
            val logFbo = framebuffer(logT)
            GLES30.glViewport(0, 0, lw, lh)
            GLES30.glUseProgram(pLog)
            bind(pLog, 0, acc, "uAcc")
            uniform2f(pLog, "uSrcSize", w.toFloat(), h.toFloat())
            draw()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, logT)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            checkGl("loglum")

            // --- 3. Финиш с кропом под формат кадра ---
            val cw = crop.width()
            val chh = crop.height()
            val out = texture(GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, cw, chh, null, GLES30.GL_NEAREST)
            framebuffer(out)
            GLES30.glViewport(0, 0, cw, chh)
            GLES30.glUseProgram(pFin)
            // Аккумулятор читается с билинейной фильтрацией (RGBA16F фильтруемый в ES 3.0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, acc)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            bind(pFin, 0, acc, "uAcc")
            bind(pFin, 1, logT, "uLogLum")
            uniform2f(pFin, "uSrcSize", w.toFloat(), h.toFloat())
            GLES30.glUniform4f(loc(pFin, "uCrop"), crop.left.toFloat(), crop.top.toFloat(), cw.toFloat(), chh.toFloat())
            val tune = if (night) NIGHT_LOOK else DAY_LOOK
            for ((k, v) in tune) uniform1f(pFin, k, v)
            uniform1f(pFin, "uSeed", (System.nanoTime() % 1000L).toFloat())
            draw()
            checkGl("finish")

            // --- 4. Чтение результата: строка 0 = верх кадра (текстуры загружены сверху вниз) ---
            val px = ByteBuffer.allocateDirect(cw * chh * 4).order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, cw, chh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
            checkGl("readPixels")
            px.rewind()
            return Bitmap.createBitmap(cw, chh, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(px) }
        }

        // ---------------- GL-утилиты ----------------

        private fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }

        private fun shader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1).also { GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, it, 0) }[0]
            if (ok == 0) {
                val log = GLES30.glGetShaderInfoLog(s); GLES30.glDeleteShader(s)
                error("Shader compile failed: $log")
            }
            return s
        }

        private fun program(vs: String, fs: String): Int {
            val v = shader(GLES30.GL_VERTEX_SHADER, vs)
            val f = shader(GLES30.GL_FRAGMENT_SHADER, fs)
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, v); GLES30.glAttachShader(p, f)
            GLES30.glBindAttribLocation(p, 0, "aPosition")
            GLES30.glLinkProgram(p)
            GLES30.glDeleteShader(v); GLES30.glDeleteShader(f)
            val ok = IntArray(1).also { GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, it, 0) }[0]
            if (ok == 0) {
                val log = GLES30.glGetProgramInfoLog(p); GLES30.glDeleteProgram(p)
                error("Program link failed: $log")
            }
            programs += p
            return p
        }

        private fun setupQuad() {
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            quadVbo = ids[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            val q = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, q, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        }

        private fun draw() = GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        /** Создаёт текстуру на служебном юните 7, чтобы не перезаписать привязки сэмплеров 0..4. */
        private fun texture(
            internal: Int, format: Int, type: Int, w: Int, h: Int, data: java.nio.Buffer?,
            minFilter: Int = GLES30.GL_LINEAR,
        ): Int {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE7)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            data?.rewind()
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, data)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                if (minFilter == GLES30.GL_NEAREST) GLES30.GL_NEAREST else GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            checkGl("texImage2D ${w}x$h fmt=0x${Integer.toHexString(internal)}")
            textures += ids[0]
            return ids[0]
        }

        private fun framebuffer(tex: Int): Int {
            val ids = IntArray(1)
            GLES30.glGenFramebuffers(1, ids, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            check(st == GLES30.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer incomplete: 0x${Integer.toHexString(st)}" }
            framebuffers += ids[0]
            return ids[0]
        }

        private fun deleteTextures(vararg ids: Int) {
            GLES30.glDeleteTextures(ids.size, ids, 0)
            ids.forEach { textures.remove(it) }
        }

        private fun bind(p: Int, unit: Int, tex: Int, name: String) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glUniform1i(loc(p, name), unit)
        }

        private fun loc(p: Int, name: String) = GLES30.glGetUniformLocation(p, name)
        private fun uniform1f(p: Int, n: String, v: Float) = GLES30.glUniform1f(loc(p, n), v)
        private fun uniform1i(p: Int, n: String, v: Int) = GLES30.glUniform1i(loc(p, n), v)
        private fun uniform2f(p: Int, n: String, a: Float, b: Float) = GLES30.glUniform2f(loc(p, n), a, b)

        private fun floats(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); rewind() }

        private fun checkGl(stage: String) {
            val e = GLES30.glGetError()
            check(e == GLES30.GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $stage" }
        }

        override fun close() {
            runCatching {
                if (textures.isNotEmpty()) GLES30.glDeleteTextures(textures.size, textures.toIntArray(), 0)
                if (framebuffers.isNotEmpty()) GLES30.glDeleteFramebuffers(framebuffers.size, framebuffers.toIntArray(), 0)
                programs.forEach { GLES30.glDeleteProgram(it) }
                if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglReleaseThread()
        }
    }

    companion object {
        private const val TAG = "PhotoMergeEngine"
        private const val EGL_OPENGL_ES3_BIT = 0x40            // EGLExt.EGL_OPENGL_ES3_BIT_KHR
        private const val MAX_MEAN_SHIFT_PX = 48f              // сильный рывок — кадр не используется

        private val glDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "PhotoMergeGL") }
            .asCoroutineDispatcher()

        /** Подобрано на синтетическом HDR-тесте; финальная настройка — по снимкам с XQ-DQ72. */
        private val DAY_LOOK = mapOf(
            "uCompress" to 0.65f, "uDetail" to 1.12f, "uExposureBoost" to 0.0f, "uHighlightRolloff" to 0.7f,
            "uShadowLift" to 0.25f, "uVibrance" to 0.16f, "uSkinWarmth" to 0.5f, "uChromaDenoise" to 0.5f,
        )
        private val NIGHT_LOOK = mapOf(
            "uCompress" to 0.6f, "uDetail" to 1.05f, "uExposureBoost" to 0.4f, "uHighlightRolloff" to 0.85f,
            "uShadowLift" to 0.35f, "uVibrance" to 0.1f, "uSkinWarmth" to 0.5f, "uChromaDenoise" to 0.85f,
        )
    }
}
