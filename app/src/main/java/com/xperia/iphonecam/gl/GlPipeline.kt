package com.xperia.iphonecam.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.xperia.iphonecam.camera.GlInputSurfaceProvider
import com.xperia.iphonecam.camera.InputTransfer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private const val TAG = "XperiaGl"
private const val EGL_RECORDABLE_ANDROID = 0x3142

/** Формат кадра в портретной ориентации телефона. */
enum class FrameAspect(val w: Int, val h: Int, val label: String) {
    R9_16(9, 16, "9:16"),
    R4_5(4, 5, "4:5"),
    R3_4(3, 4, "3:4"),
    R16_9(16, 9, "16:9");

    val ratio: Float get() = w.toFloat() / h
}

/** Параметры шейдера iphone_look_shader.frag (значения по умолчанию — «iPhone look»). */
data class LookParams(
    val exposureEv: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val toneExposure: Float = 0.82f,
    val highlightRolloff: Float = 0.7f,
    val shadowLift: Float = 0.25f,
    val microContrast: Float = 0.35f,
    val vibrance: Float = 0.18f,
    val skinWarmth: Float = 0.5f,
)

/**
 * GL-конвейер: SurfaceTexture (кадры Camera2) → iphone_look_shader.frag →
 *  • EGL-поверхность превью (SurfaceView);
 *  • EGL-поверхность входа MediaCodec (при записи).
 * Кроп под формат кадра делается текстурными координатами — превью и файл совпадают.
 */
class GlPipeline(context: Context) {

    private val appContext = context.applicationContext
    private val thread = HandlerThread("XperiaGl").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderW = 0
    private var encoderH = 0

    private var program = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private val uniformCache = HashMap<String, Int>()
    private var oesTex = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private lateinit var cameraSurface: Surface
    private val texMatrix = FloatArray(16)
    private var frameIndex = 0
    private var released = false

    @Volatile var look = LookParams()
    @Volatile var aspect = FrameAspect.R9_16
    @Volatile var inputTransfer: InputTransfer = InputTransfer.SDR_BT709
    @Volatile private var inputSize = Size(1920, 1080)

    private val quad: FloatBuffer = floatBufferOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val texCoords: FloatBuffer = floatBufferOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

    init {
        runSync {
            setupEgl()
            setupGl()
        }
    }

    /** Поверхность для XperiaCameraController.startSession(). */
    val inputSurfaceProvider = GlInputSurfaceProvider { _, bufferSize ->
        inputSize = bufferSize
        surfaceTexture.setDefaultBufferSize(bufferSize.width, bufferSize.height)
        cameraSurface
    }

    /** Размер видеофайла для формата кадра: короткая сторона = 1080 (FHD) или 2160 (4K). */
    fun encoderSizeFor(shortSide: Int, frameAspect: FrameAspect = aspect): Size {
        val r = frameAspect.ratio
        return if (r <= 1f) Size(even(shortSide), even((shortSide / r).roundToInt()))
        else Size(even((shortSide * r).roundToInt()), even(shortSide))
    }

    fun setPreviewSurface(surface: Surface, width: Int, height: Int) = runSync {
        destroyPreview()
        if (surface.isValid) {
            previewEgl = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
            checkEgl("eglCreateWindowSurface(preview)")
            previewW = width
            previewH = height
        }
    }

    fun clearPreviewSurface() = runSync { destroyPreview() }

    fun attachEncoder(surface: Surface, width: Int, height: Int) = runSync {
        destroyEncoder()
        encoderEgl = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        checkEgl("eglCreateWindowSurface(encoder)")
        encoderW = width
        encoderH = height
    }

    fun detachEncoder() = runSync { destroyEncoder() }

    fun release() {
        runSync {
            if (released) return@runSync
            released = true
            destroyPreview()
            destroyEncoder()
            surfaceTexture.setOnFrameAvailableListener(null)
            cameraSurface.release()
            surfaceTexture.release()
            if (program != 0) GLES30.glDeleteProgram(program)
            if (oesTex != 0) GLES30.glDeleteTextures(1, intArrayOf(oesTex), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        thread.quitSafely()
    }

    /* ------------------------------------------------------------------------------------------ */

    private fun setupEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "No EGL config for ES3 + recordable"
        }
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(
            display, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        checkEgl("eglCreateContext")
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)) { "eglMakeCurrent(pbuffer) failed" }
    }

    private fun setupGl() {
        val fragmentSrc = appContext.assets.open("iphone_look_shader.frag").bufferedReader().use { it.readText() }
        program = linkProgram(VERTEX_SHADER, fragmentSrc)
        aPosition = GLES30.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES30.glGetAttribLocation(program, "aTexCoord")

        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        oesTex = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        surfaceTexture = SurfaceTexture(oesTex).apply {
            setDefaultBufferSize(inputSize.width, inputSize.height)
            setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        }
        cameraSurface = Surface(surfaceTexture)
    }

    private fun onFrameAvailable() {
        if (released) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
        try {
            surfaceTexture.updateTexImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateTexImage failed", e); return
        }
        surfaceTexture.getTransformMatrix(texMatrix)
        frameIndex++

        if (previewEgl != EGL14.EGL_NO_SURFACE && previewW > 0 && previewH > 0) {
            EGL14.eglMakeCurrent(display, previewEgl, previewEgl, eglContext)
            // Превью: вписываем формат кадра в экран
            val r = aspect.ratio
            val vw: Int
            val vh: Int
            if (previewW.toFloat() / previewH > r) { vh = previewH; vw = (previewH * r).roundToInt() }
            else { vw = previewW; vh = (previewW / r).roundToInt() }
            draw(previewW, previewH, (previewW - vw) / 2, (previewH - vh) / 2, vw, vh)
            EGL14.eglSwapBuffers(display, previewEgl)
        }
        if (encoderEgl != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, encoderEgl, encoderEgl, eglContext)
            draw(encoderW, encoderH, 0, 0, encoderW, encoderH)
            // Единые часы с AudioRecord (System.nanoTime) — без рассинхрона звука
            EGLExt.eglPresentationTimeANDROID(display, encoderEgl, System.nanoTime())
            EGL14.eglSwapBuffers(display, encoderEgl)
        }
    }

    private fun draw(surfaceW: Int, surfaceH: Int, x: Int, y: Int, w: Int, h: Int) {
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glViewport(x, y, w, h)

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(u("uCameraTex"), 0)
        GLES30.glUniformMatrix4fv(u("uTexMatrix"), 1, false, texMatrix, 0)

        // Матрица SurfaceTexture уже поворачивает кадр в портрет: пропорции содержимого = h/w буфера
        val src = inputSize
        val contentRatio = src.height.toFloat() / src.width
        val target = aspect.ratio
        val sx: Float
        val sy: Float
        if (target < contentRatio) { sx = target / contentRatio; sy = 1f } else { sx = 1f; sy = contentRatio / target }
        GLES30.glUniform4f(u("uCrop"), (1f - sx) / 2f, (1f - sy) / 2f, sx, sy)

        val p = look
        GLES30.glUniform1i(u("uInputTransfer"), if (inputTransfer == InputTransfer.HLG_BT2020) 1 else 0)
        GLES30.glUniform2f(u("uTexelSize"), 1f / src.width, 1f / src.height)
        GLES30.glUniform1f(u("uExposureEv"), p.exposureEv)
        GLES30.glUniform1f(u("uTemperature"), p.temperature)
        GLES30.glUniform1f(u("uTint"), p.tint)
        GLES30.glUniform1f(u("uHdrWhiteScale"), 1000f / 203f)
        GLES30.glUniform1f(u("uToneExposure"), p.toneExposure)
        GLES30.glUniform1f(u("uHighlightRolloff"), p.highlightRolloff)
        GLES30.glUniform1f(u("uShadowLift"), p.shadowLift)
        GLES30.glUniform1f(u("uMicroContrast"), p.microContrast)
        GLES30.glUniform1f(u("uVibrance"), p.vibrance)
        GLES30.glUniform1f(u("uSkinWarmth"), p.skinWarmth)
        GLES30.glUniform1f(u("uFrameIndex"), (frameIndex % 4096).toFloat())

        GLES30.glEnableVertexAttribArray(aPosition)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glEnableVertexAttribArray(aTexCoord)
        GLES30.glVertexAttribPointer(aTexCoord, 2, GLES30.GL_FLOAT, false, 0, texCoords)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glDisableVertexAttribArray(aTexCoord)
    }

    private fun u(name: String): Int = uniformCache.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    private fun destroyPreview() {
        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(display, previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
        }
    }

    private fun destroyEncoder() {
        if (encoderEgl != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(display, encoderEgl)
            encoderEgl = EGL14.EGL_NO_SURFACE
        }
    }

    private fun runSync(block: () -> Unit) {
        if (Thread.currentThread() === thread) { block(); return }
        val latch = CountDownLatch(1)
        var error: Throwable? = null
        handler.post {
            try { block() } catch (t: Throwable) { error = t } finally { latch.countDown() }
        }
        if (!latch.await(3, TimeUnit.SECONDS)) Log.w(TAG, "GL task timed out")
        error?.let { throw it }
    }

    private fun linkProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw IllegalStateException("Program link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compile(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    private fun checkEgl(op: String) {
        val err = EGL14.eglGetError()
        check(err == EGL14.EGL_SUCCESS) { "$op: EGL error 0x${Integer.toHexString(err)}" }
    }

    private companion object {
        fun even(v: Int) = v - (v and 1)

        fun floatBufferOf(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(v); position(0)
            }

        const val VERTEX_SHADER = """#version 300 es
in vec4 aPosition;
in vec2 aTexCoord;
uniform mat4 uTexMatrix;
uniform vec4 uCrop;   // xy — смещение, zw — масштаб (кроп под формат кадра в портретных координатах)
out vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vec2 tc = uCrop.xy + aTexCoord * uCrop.zw;
    vTexCoord = (uTexMatrix * vec4(tc, 0.0, 1.0)).xy;
}
"""
    }
}
