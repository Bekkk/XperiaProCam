/*
 * XperiaCameraController.kt
 *
 * Camera2-контроллер для Sony Xperia 1 V (XQ-DQ72, Snapdragon 8 Gen 2, Android 15).
 *
 *  • Обнаружение всех физических модулей (UW 16 мм / Wide 24 мм Exmor T / Tele 85–125 мм / Front),
 *    включая физические камеры, скрытые внутри логической мульти-камеры.
 *  • Классификация по 35-мм эквиваленту фокусного расстояния (без хардкода camera ID — ID
 *    различаются между прошивками Sony).
 *  • CameraCaptureSession: GL-вход (превью + видео) + ZSL ring buffer (YUV / P010 10-bit),
 *    HLG10 10-bit, гибридная стабилизация OIS + EIS (PREVIEW_STABILIZATION),
 *    автоматическая деградация конфигурации, если комбинация потоков не поддерживается HAL.
 *  • Плавный Face/Eye AF + face-priority AE, детектор низкой освещённости (Auto Night),
 *    ZSL + HDR-брекетинг / ночная серия с ручной экспозицией.
 *
 * minSdk 33, targetSdk 35. Зависимости: kotlinx-coroutines-android.
 */
@file:Suppress("MemberVisibilityCanBePrivate")

package com.xperia.iphonecam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.Face
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import android.view.Surface
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val TAG = "XperiaCam"

/* =============================================================================================
 *  Публичные модели
 * ============================================================================================= */

enum class LensRole { ULTRA_WIDE, WIDE, TELEPHOTO, FRONT }

enum class CaptureMode { PHOTO, VIDEO }

enum class VideoResolution(val width: Int, val height: Int) {
    FHD(1920, 1080), UHD(3840, 2160);
    val size: Size get() = Size(width, height)
}

/** Передаточная функция кадров, приходящих в GL и в ZSL-буфер. Нужна шейдеру и merge-движку. */
enum class InputTransfer { SDR_BT709, HLG_BT2020 }

data class SessionSpec(
    val role: LensRole = LensRole.WIDE,
    val mode: CaptureMode = CaptureMode.PHOTO,
    val videoResolution: VideoResolution = VideoResolution.FHD,
    val fps: Int = 30,
    /** 10-bit HLG10 с Exmor T. На выходе шейдер всё равно приводит к SDR Rec.709. */
    val prefer10BitHlg: Boolean = true,
    /** ZSL ring buffer (только в режиме PHOTO). */
    val zslEnabled: Boolean = true,
    /** false = отключить аппаратный шарп Sony (EDGE_MODE_OFF); микроконтраст делает шейдер. */
    val hardwareSharpening: Boolean = false,
    /** OIS + EIS одновременно. Документация Camera2 предупреждает о возможном взаимном влиянии —
     *  фактический режим, применённый HAL, публикуется в [ControllerState.Running]. */
    val hybridOisEis: Boolean = true,
    /**
     * true — снимки идут в PhotoMergeEngine (HDR/Night): HAL-шумодав минимальный, ZSL-серия + брекетинг.
     * false — один ZSL-кадр с HAL-обработкой (резервный путь PhotoSaver.save).
     */
    val multiFrameMerge: Boolean = false,
)

/** GL-слой создаёт SurfaceTexture, вызывает setDefaultBufferSize(bufferSize) и возвращает Surface. */
fun interface GlInputSurfaceProvider {
    fun provide(lens: LensDescriptor, bufferSize: Size): Surface
}

data class ExposureStats(
    val iso: Int,
    val exposureTimeNs: Long,
    val aperture: Float,
    val sceneEv100: Float,
    val oisActive: Boolean,
    val videoStabilizationMode: Int,
)

sealed interface ControllerState {
    data object Idle : ControllerState
    data class Opening(val role: LensRole) : ControllerState
    data class Running(
        val lens: LensDescriptor,
        val glBufferSize: Size,
        val transfer: InputTransfer,
        val zslFormat: Int?,
        val zslSize: Size?,
        val fpsRange: Range<Int>,
        val videoStabilizationMode: Int,
        val oisRequested: Boolean,
    ) : ControllerState
    data class Error(val message: String, val cause: Throwable? = null) : ControllerState
}

/** Один кадр серии. Вызывающая сторона ОБЯЗАНА закрыть (close) кадр до закрытия сессии. */
class CapturedFrame internal constructor(
    val image: Image,
    val result: TotalCaptureResult,
    /** Смещение экспозиции относительно текущего AE (EV). */
    val evOffset: Float,
    val isZsl: Boolean,
    /** Физический модуль внутри логической камеры (п.2): его метаданные лежат в physicalCameraTotalResults. */
    val physicalId: String? = null,
) : AutoCloseable {
    /** Метаданные именно того модуля, который снимал кадр. */
    val lensResult: CaptureResult get() = physicalId?.let { result.physicalCameraTotalResults[it] } ?: result
    val timestampNs: Long get() = image.timestamp
    val exposureTimeNs: Long get() = lensResult.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
    val iso: Int get() = lensResult.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
    override fun close() = image.close()
}

/** Серия для HDR/Night-слияния (выравнивание + merge выполняет GPU-движок). */
class FrameBundle internal constructor(
    val lens: LensDescriptor,
    val isNight: Boolean,
    val format: Int,
    val transfer: InputTransfer,
    /** Опорный кадр для выравнивания — ZSL-кадр, ближайший к моменту нажатия (или самый резкий ночной). */
    val reference: CapturedFrame?,
    val frames: List<CapturedFrame>,
    val zoomRatio: Float,
) : AutoCloseable {
    override fun close() = frames.forEach { runCatching { it.close() } }
}

/* =============================================================================================
 *  Описание физического модуля
 * ============================================================================================= */

class LensDescriptor internal constructor(
    val role: LensRole,
    /** ID для CameraManager.openCamera(). */
    val openId: String,
    /** Физический ID, если модуль доступен только как часть логической мульти-камеры [openId]. */
    val physicalId: String?,
    /** Ожидаемый сенсор XQ-DQ72 (Camera2 не сообщает имя сенсора — только для логов/UI). */
    val expectedSensor: String,
    /** Характеристики самого модуля (фокусные, сенсор, OIS, диапазоны выдержки/ISO, потоки). */
    val characteristics: CameraCharacteristics,
    /**
     * Характеристики устройства, которое реально открывается ([openId]).
     * Для скрытого физического модуля это ЛОГИЧЕСКАЯ камера: обычные ключи запроса (AF/AE/AWB, fps,
     * стабилизация, регионы, лица, 10-bit профили) HAL проверяет по ней (п.2 ревью).
     */
    val requestCharacteristics: CameraCharacteristics = characteristics,
) {
    val facing: Int = characteristics.get(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_EXTERNAL
    val sensorOrientation: Int = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val focalLengthsMm: FloatArray =
        (characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: floatArrayOf()).sortedArray()
    val sensorPhysicalSize: SizeF = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: SizeF(0f, 0f)
    val cropFactor: Float = cropFactorOf(characteristics)
    val equivFocalMm: FloatArray = FloatArray(focalLengthsMm.size) { focalLengthsMm[it] * cropFactor }
    val apertures: FloatArray = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: floatArrayOf()
    val activeArray: Rect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect()
    val pixelArray: Size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: Size(0, 0)

    /** Активная матрица в координатах запроса: лица (STATISTICS_FACES) и AF/AE-регионы — по логической камере. */
    val requestActiveArray: Rect =
        requestCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: activeArray

    /**
     * Ключи, которые можно переопределить для физического модуля через setPhysicalCameraKey().
     * Источник — getAvailablePhysicalCameraRequestKeys() ЛОГИЧЕСКОЙ камеры; список может быть null/пустым.
     */
    val physicalRequestKeys: Set<CaptureRequest.Key<*>> =
        if (physicalId == null) emptySet()
        else requestCharacteristics.availablePhysicalCameraRequestKeys?.toSet() ?: emptySet()

    /** true — ключ модуля можно применить именно к этому модулю. */
    fun canSetPerLens(key: CaptureRequest.Key<*>): Boolean = physicalId == null || key in physicalRequestKeys

    /** Зум задаётся физическим ключом, только если HAL это разрешает; иначе — логическим. */
    val zoomViaPhysicalKey: Boolean =
        physicalId != null && CaptureRequest.CONTROL_ZOOM_RATIO in physicalRequestKeys
    val zoomRatioRange: Range<Float> = (if (zoomViaPhysicalKey) characteristics else requestCharacteristics).let { ch ->
        ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            ?: Range(1f, ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
    }
    val capabilities: IntArray = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    val requestCapabilities: IntArray =
        requestCharacteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    val hardwareLevel: Int = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    val isLogicalMultiCamera: Boolean =
        capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
    val oisAvailable: Boolean = (characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?: intArrayOf()).contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    val videoStabilizationModes: IntArray =
        requestCharacteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
    val supports10Bit: Boolean =
        requestCapabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)
    val dynamicRangeProfiles: DynamicRangeProfiles? =
        requestCharacteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
    val supportsHlg10: Boolean =
        supports10Bit && dynamicRangeProfiles?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
    /**
     * Ручная экспозиция возможна, если MANUAL_SENSOR есть у модуля, а для скрытого модуля — ещё и у логической
     * камеры (AE_MODE_OFF — логический ключ), и выдержку/ISO/длительность кадра можно задать физическими ключами.
     */
    val manualSensor: Boolean =
        capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
            (physicalId == null || (
                requestCapabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                    listOf(CaptureRequest.SENSOR_EXPOSURE_TIME, CaptureRequest.SENSOR_SENSITIVITY,
                        CaptureRequest.SENSOR_FRAME_DURATION).all { canSetPerLens(it) }))
    /** Диапазоны логической камеры — для валидных логических значений при AE_MODE_OFF. */
    val requestExposureTimeRange: Range<Long>? =
        requestCharacteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val requestSensitivityRange: Range<Int>? =
        requestCharacteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val ultraHighResolution: Boolean =
        capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
    val afModes: IntArray = requestCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    val faceDetectModes: IntArray =
        requestCharacteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
    val maxAfRegions: Int = requestCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = requestCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val edgeModes: IntArray = requestCharacteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
    val noiseReductionModes: IntArray =
        requestCharacteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
    val aeFpsRanges: Array<Range<Int>> =
        requestCharacteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
    val aeCompensationRange: Range<Int> =
        requestCharacteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val aeCompensationStep: Rational =
        requestCharacteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)
    val exposureTimeRange: Range<Long>? = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val sensitivityRange: Range<Int>? = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val timestampIsRealtime: Boolean = requestCharacteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    val streamMap: StreamConfigurationMap =
        characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("No stream configuration map for $openId/$physicalId")

    /**
     * Непрерывный оптический зум (перископ 85–125 мм): HAL публикует более одного фокусного И
     * LENS_FOCAL_LENGTH можно задать этому модулю (для скрытого модуля — только через физический ключ).
     */
    val hasContinuousOpticalZoom: Boolean
        get() = focalLengthsMm.size > 1 && canSetPerLens(CaptureRequest.LENS_FOCAL_LENGTH)
    val minEquivFocalMm: Float get() = equivFocalMm.minOrNull() ?: 0f
    val maxEquivFocalMm: Float get() = equivFocalMm.maxOrNull() ?: 0f

    override fun toString(): String = buildString {
        append("$role[open=$openId")
        physicalId?.let { append(", physical=$it") }
        append("] ~$expectedSensor f=${focalLengthsMm.joinToString { "%.2f".format(it) }}mm ")
        append("eq=${equivFocalMm.joinToString { "%.0f".format(it) }}mm crop=${"%.2f".format(cropFactor)} ")
        append("sensor=${sensorPhysicalSize} zoom=$zoomRatioRange OIS=$oisAvailable HLG10=$supportsHlg10 ")
        append("manual=$manualSensor UHR=$ultraHighResolution hw=$hardwareLevel")
        if (physicalId != null) append(" physKeys=${physicalRequestKeys.size} zoomPhys=$zoomViaPhysicalKey")
    }

    companion object {
        /** Диагональ кадра 35 мм = 43.27 мм. */
        internal fun cropFactorOf(chars: CameraCharacteristics): Float {
            val s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 1f
            val diag = hypot(s.width, s.height)
            return if (diag > 0f) 43.27f / diag else 1f
        }
    }
}

class CameraInventory internal constructor(
    val lenses: Map<LensRole, LensDescriptor>,
    val allCandidates: List<LensDescriptor>,
    val logicalMultiCameraIds: List<String>,
    val isXperia1V: Boolean,
) {
    /** База «1x» — фактический эквивалент основной камеры (≈24 мм). */
    val baseEquivFocalMm: Float = lenses[LensRole.WIDE]?.minEquivFocalMm?.takeIf { it > 0f } ?: 24f

    /** Пресеты для кнопок UI: 0.7x, 1x, 2x, 3.5x, 5.2x (рассчитываются по реальным данным HAL). */
    val zoomPresets: List<Float> = buildList {
        lenses[LensRole.ULTRA_WIDE]?.let { add(it.minEquivFocalMm / baseEquivFocalMm) }
        add(1f); add(2f)
        lenses[LensRole.TELEPHOTO]?.let {
            add(it.minEquivFocalMm / baseEquivFocalMm)
            if (it.hasContinuousOpticalZoom) add(it.maxEquivFocalMm / baseEquivFocalMm)
        }
    }

    fun describe(): String = buildString {
        appendLine("Device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DISPLAY}) xperia1V=$isXperia1V")
        appendLine("Logical multi-cameras: $logicalMultiCameraIds")
        lenses.values.forEach { appendLine("  SELECTED $it") }
        allCandidates.filter { c -> lenses.values.none { it === c } }.forEach { appendLine("  other    $it") }
        appendLine("Zoom presets: ${zoomPresets.joinToString { "%.2fx".format(it) }}")
    }
}

/* =============================================================================================
 *  Контроллер
 * ============================================================================================= */

class XperiaCameraController(context: Context) : AutoCloseable {

    private val manager: CameraManager =
        context.applicationContext.getSystemService(CameraManager::class.java)

    private val cameraThread = HandlerThread("XperiaCamera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { cameraHandler.post(it) }
    private val cameraDispatcher = cameraHandler.asCoroutineDispatcher("XperiaCameraDispatcher")

    private val zslThread = HandlerThread("XperiaZsl").apply { start() }
    private val zslHandler = Handler(zslThread.looper)

    private val scope = CoroutineScope(SupervisorJob() + cameraDispatcher)
    private val mutex = Mutex()

    val inventory: CameraInventory by lazy { discover() }

    private val _state = MutableStateFlow<ControllerState>(ControllerState.Idle)
    val state: StateFlow<ControllerState> = _state.asStateFlow()

    private val _nightMode = MutableStateFlow(false)
    /** true — сцена тёмная, следующий снимок пойдёт ночной серией (автоматически, без переключателя). */
    val nightMode: StateFlow<Boolean> = _nightMode.asStateFlow()

    private val _exposure = MutableStateFlow<ExposureStats?>(null)
    val exposure: StateFlow<ExposureStats?> = _exposure.asStateFlow()

    private val _focusRegion = MutableStateFlow<RectF?>(null)
    /** Нормализованная (0..1, координаты сенсора до поворота) рамка лица/глаз для отрисовки в UI. */
    val focusRegion: StateFlow<RectF?> = _focusRegion.asStateFlow()

    private val _uiZoom = MutableStateFlow(1f)
    val uiZoom: StateFlow<Float> = _uiZoom.asStateFlow()

    /* -------------------------- внутреннее состояние сессии -------------------------- */

    private data class Controls(
        val zoomRatio: Float = 1f,
        val focalLengthMm: Float? = null,
        val aeCompIndex: Int = 0,
        val afRegions: Array<MeteringRectangle>? = null,
        val aeRegions: Array<MeteringRectangle>? = null,
    )

    private class Active(
        val spec: SessionSpec,
        val lens: LensDescriptor,
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val sessionClosed: CompletableDeferred<Unit>,
        val glSurface: Surface,
        val glSize: Size,
        val transfer: InputTransfer,
        val zslReader: ImageReader?,
        val zsl: ZslRingBuffer?,
        val zslFormat: Int?,
        val zslMinFrameDurationNs: Long,
        val fpsRange: Range<Int>,
        val stabilizationMode: Int,
        val faceTracker: FaceFocusTracker,
        val lowLight: LowLightDetector,
    )

    @Volatile private var device: CameraDevice? = null
    @Volatile private var active: Active? = null
    @Volatile private var controls = Controls()
    /** Последний результат СНИМАЮЩЕГО модуля (для скрытого — физический). */
    @Volatile private var lastResult: CaptureResult? = null
    private var lastSpec: SessionSpec? = null
    private var lastProvider: GlInputSurfaceProvider? = null

    /* =========================================================================================
     *  1. Обнаружение камер XQ-DQ72
     * ========================================================================================= */

    private fun discover(): CameraInventory {
        val publicIds = manager.cameraIdList.toSet()
        val candidates = mutableListOf<LensDescriptor>()
        val logicalIds = mutableListOf<String>()

        for (id in manager.cameraIdList) {
            val chars = try { manager.getCameraCharacteristics(id) } catch (e: Exception) {
                Log.w(TAG, "Cannot read characteristics of $id", e); continue
            }
            classify(chars)?.let { role -> describeOrNull(role, id, null, chars)?.let(candidates::add) }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                logicalIds += id
                for (pid in chars.physicalCameraIds) {
                    if (pid in publicIds) continue // модуль уже доступен напрямую — откроем его как standalone
                    val pChars = try { manager.getCameraCharacteristics(pid) } catch (e: Exception) {
                        Log.w(TAG, "Hidden physical camera $pid of $id is not readable", e); continue
                    }
                    classify(pChars)?.let { role ->
                        describeOrNull(role, id, pid, pChars, requestChars = chars)?.let(candidates::add)
                    }
                }
            }
        }

        fun hwRank(level: Int) = when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> 3
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> 2
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> 1
            else -> 0
        }

        // Приоритет: standalone-камера > физическая внутри логической; не-логическая > логическая;
        // выше hardware level; для TELE — модуль с непрерывным оптическим зумом.
        val selected = candidates.groupBy { it.role }.mapValues { (_, list) ->
            list.sortedWith(
                compareBy<LensDescriptor>(
                    { it.physicalId != null },
                    { it.isLogicalMultiCamera },
                    { -hwRank(it.hardwareLevel) },
                    { if (it.hasContinuousOpticalZoom) 0 else 1 },
                )
            ).first()
        }

        val model = Build.MODEL.uppercase()
        val isXperia1V = model.startsWith("XQ-DQ")  // XQ-DQ72 (EU/Global), XQ-DQ54, XQ-DQ62 и др.
        val inv = CameraInventory(selected, candidates, logicalIds, isXperia1V)

        validateAgainstXq72(inv)
        Log.i(TAG, inv.describe())
        return inv
    }

    private fun classify(chars: CameraCharacteristics): LensRole? {
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
        if (facing == CameraMetadata.LENS_FACING_FRONT) return LensRole.FRONT
        if (facing != CameraMetadata.LENS_FACING_BACK) return null
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: return null
        if (focals.isEmpty()) return null
        val minEq = focals.min() * LensDescriptor.cropFactorOf(chars)
        return when {
            minEq < 20f -> LensRole.ULTRA_WIDE          // 16 мм  (IMX563)
            minEq < 40f -> LensRole.WIDE                // 24 мм  (IMX888 Exmor T)
            minEq >= 60f -> LensRole.TELEPHOTO          // 85–125 мм (IMX650)
            else -> null                                // промежуточные виртуальные модули игнорируем
        }
    }

    private fun describeOrNull(
        role: LensRole,
        openId: String,
        physicalId: String?,
        chars: CameraCharacteristics,
        requestChars: CameraCharacteristics = chars,
    ) =
        try {
            LensDescriptor(
                role = role,
                openId = openId,
                physicalId = physicalId,
                expectedSensor = when (role) {
                    LensRole.ULTRA_WIDE -> "IMX563 16mm"
                    LensRole.WIDE -> "IMX888 Exmor T 1/1.35\" 24mm"
                    LensRole.TELEPHOTO -> "IMX650 85–125mm"
                    LensRole.FRONT -> "IMX663 24mm"
                },
                characteristics = chars,
                requestCharacteristics = requestChars,
            )
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Skip $openId/$physicalId: ${e.message}"); null
        }

    private fun validateAgainstXq72(inv: CameraInventory) {
        if (!inv.isXperia1V) {
            Log.w(TAG, "Not an Xperia 1 V (${Build.MODEL}); discovery is generic, presets may differ"); return
        }
        val expected = mapOf(
            LensRole.ULTRA_WIDE to (16f to 16f),
            LensRole.WIDE to (24f to 24f),
            LensRole.TELEPHOTO to (85f to 125f),
            LensRole.FRONT to (24f to 24f),
        )
        expected.forEach { (role, range) ->
            val lens = inv.lenses[role]
            if (lens == null) {
                Log.w(TAG, "XQ-DQ72: $role is NOT exposed to third-party apps by this firmware")
                return@forEach
            }
            if (abs(lens.minEquivFocalMm - range.first) / range.first > 0.15f) {
                Log.w(TAG, "XQ-DQ72: $role reports ${lens.minEquivFocalMm}mm eq, expected ~${range.first}mm")
            }
            if (role == LensRole.TELEPHOTO && !lens.hasContinuousOpticalZoom) {
                Log.w(TAG, "XQ-DQ72: tele publishes a single focal length — 85–125 mm range will be emulated " +
                    "with CONTROL_ZOOM_RATIO (digital) above the published focal length")
            }
        }
    }

    /* =========================================================================================
     *  2. Открытие камеры и сессии
     * ========================================================================================= */

    suspend fun startSession(spec: SessionSpec, provider: GlInputSurfaceProvider): ControllerState.Running =
        withContext(cameraDispatcher) { mutex.withLock { startSessionLocked(spec, provider) } }

    private suspend fun startSessionLocked(spec: SessionSpec, provider: GlInputSurfaceProvider): ControllerState.Running {
        val lens = inventory.lenses[spec.role]
            ?: throw IllegalArgumentException("Lens ${spec.role} is not available on this device")
        val previousLens = active?.lens
        _state.value = ControllerState.Opening(spec.role)
        try {
            closeSessionLocked()

            val dev = device?.takeIf { it.id == lens.openId } ?: run {
                closeDeviceLocked()
                openDevice(lens.openId).also { device = it }
            }

            val glSize = chooseGlInputSize(lens, spec)
            val glSurface = provider.provide(lens, glSize)
            val fpsRange = chooseFpsRange(lens, spec)
            val stabMode = chooseStabilizationMode(lens, spec)

            // Если смена линзы — сбрасываем фокусное/зум под новую линзу, EV сохраняем.
            if (previousLens !== lens) controls = Controls(aeCompIndex = controls.aeCompIndex)

            val result = createWithFallback(dev, lens, spec, glSurface, glSize, fpsRange, stabMode)
            active = result
            lastSpec = spec
            lastProvider = provider
            applyRepeating()

            val running = ControllerState.Running(
                lens = lens,
                glBufferSize = glSize,
                transfer = result.transfer,
                zslFormat = result.zslFormat,
                zslSize = result.zslReader?.let { Size(it.width, it.height) },
                fpsRange = fpsRange,
                videoStabilizationMode = stabMode,
                oisRequested = lens.oisAvailable && (spec.hybridOisEis ||
                    stabMode == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
            )
            _state.value = running
            Log.i(TAG, "Session running: $running")
            return running
        } catch (t: Throwable) {
            _state.value = ControllerState.Error(t.message ?: t.javaClass.simpleName, t)
            throw t
        }
    }

    @SuppressLint("MissingPermission") // разрешение CAMERA проверяется в UI до вызова startSession()
    private suspend fun openDevice(id: String): CameraDevice = suspendCancellableCoroutine { cont ->
        manager.openCamera(id, cameraExecutor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (cont.isActive) cont.resume(camera) else camera.close()
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (device === camera) { device = null; active = null }
                if (cont.isActive) cont.resumeWithException(
                    CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED, "Camera $id disconnected")
                ) else _state.value = ControllerState.Error("Camera $id disconnected (taken by another app?)")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (device === camera) { device = null; active = null }
                val msg = "Camera $id error ${errorName(error)}"
                if (cont.isActive) cont.resumeWithException(IllegalStateException(msg))
                else _state.value = ControllerState.Error(msg)
            }
        })
    }

    /** Попытки от максимального качества к совместимому. Каждая попытка проверяется HAL заранее. */
    private suspend fun createWithFallback(
        dev: CameraDevice,
        lens: LensDescriptor,
        spec: SessionSpec,
        glSurface: Surface,
        glSize: Size,
        fpsRange: Range<Int>,
        stabMode: Int,
    ): Active {
        data class Attempt(val tenBit: Boolean, val zslFormat: Int?)

        val wantHlg = spec.prefer10BitHlg && lens.supportsHlg10
        val wantZsl = spec.mode == CaptureMode.PHOTO && spec.zslEnabled
        val p010Available = lens.streamMap.outputFormats.contains(ImageFormat.YCBCR_P010)

        val attempts = buildList {
            if (wantHlg && wantZsl && p010Available) add(Attempt(true, ImageFormat.YCBCR_P010))
            if (wantHlg && wantZsl && canMixProfiles(lens, DynamicRangeProfiles.HLG10, DynamicRangeProfiles.STANDARD))
                add(Attempt(true, ImageFormat.YUV_420_888))
            if (wantHlg && !wantZsl) add(Attempt(true, null))
            if (wantZsl) add(Attempt(false, ImageFormat.YUV_420_888))
            add(Attempt(false, null))
        }.distinct()

        var lastError: Throwable? = null
        for (attempt in attempts) {
            val zslSize = attempt.zslFormat?.let { chooseZslSize(lens, it) }
            if (attempt.zslFormat != null && zslSize == null) continue

            val zsl = zslSize?.let { ZslRingBuffer(ZSL_RING_CAPACITY) }
            val reader = zslSize?.let { size ->
                ImageReader.newInstance(size.width, size.height, attempt.zslFormat!!,
                    ZSL_RING_CAPACITY + MAX_BURST_FRAMES + 3).apply {
                    setOnImageAvailableListener({ r -> zsl!!.onImageAvailable(r) }, zslHandler)
                }
            }

            val profile = if (attempt.tenBit) DynamicRangeProfiles.HLG10 else DynamicRangeProfiles.STANDARD
            val outputs = buildList {
                add(OutputConfiguration(glSurface).apply {
                    lens.physicalId?.let { setPhysicalCameraId(it) }
                    setDynamicRangeProfile(profile)
                })
                reader?.let { r ->
                    add(OutputConfiguration(r.surface).apply {
                        lens.physicalId?.let { setPhysicalCameraId(it) }
                        setDynamicRangeProfile(
                            if (attempt.zslFormat == ImageFormat.YCBCR_P010) DynamicRangeProfiles.HLG10
                            else DynamicRangeProfiles.STANDARD
                        )
                    })
                }
            }

            val template = templateFor(spec)
            val configureParams: CaptureRequest.Builder.() -> Unit = {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode)
            }
            val params = dev.createCaptureRequest(template).apply(configureParams).build()

            if (querySupport(lens.openId, dev, outputs, params, template, configureParams) == false) {
                Log.i(TAG, "HAL rejects $attempt (glSize=$glSize zsl=$zslSize) — degrading")
                reader?.close(); zsl?.close(); continue
            }

            try {
                val closed = CompletableDeferred<Unit>()
                val session = createSession(dev, outputs, params, closed)
                val zslMinFd = if (reader != null && attempt.zslFormat != null)
                    lens.streamMap.getOutputMinFrameDuration(attempt.zslFormat, zslSize!!) else 0L
                return Active(
                    spec = spec, lens = lens, device = dev, session = session, sessionClosed = closed,
                    glSurface = glSurface, glSize = glSize,
                    transfer = if (attempt.tenBit) InputTransfer.HLG_BT2020 else InputTransfer.SDR_BT709,
                    zslReader = reader, zsl = zsl, zslFormat = attempt.zslFormat, zslMinFrameDurationNs = zslMinFd,
                    fpsRange = fpsRange, stabilizationMode = stabMode,
                    faceTracker = FaceFocusTracker(lens), lowLight = LowLightDetector(),
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Session creation failed for $attempt", t)
                lastError = t
                reader?.close(); zsl?.close()
            }
        }
        throw IllegalStateException("No supported stream combination for ${lens.role}", lastError)
    }

    private suspend fun createSession(
        dev: CameraDevice,
        outputs: List<OutputConfiguration>,
        params: CaptureRequest,
        closed: CompletableDeferred<Unit>,
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(session) else session.close()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("onConfigureFailed"))
                }
                override fun onClosed(session: CameraCaptureSession) { closed.complete(Unit) }
            }
        )
        config.setSessionParameters(params)
        dev.createCaptureSession(config)
    }

    /**
     * Проверка конфигурации сессии (включая session parameters).
     *  1. API 35+: CameraDevice.CameraDeviceSetup — работает без открытого CameraDevice, но только если
     *     INFO_SESSION_CONFIGURATION_QUERY_VERSION ≥ VANILLA_ICE_CREAM и isCameraDeviceSetupSupported(id).
     *  2. Иначе — CameraDevice.isSessionConfigurationSupported() (API 29+, не устаревший; не предназначен
     *     для перебора всех комбинаций — у нас ≤ 5 попыток).
     * @return true/false — ответ HAL; null — проверка недоступна (пробуем создать сессию напрямую).
     */
    private fun querySupport(
        cameraId: String,
        dev: CameraDevice,
        outputs: List<OutputConfiguration>,
        params: CaptureRequest,
        template: Int,
        configureParams: CaptureRequest.Builder.() -> Unit,
    ): Boolean? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            querySupportViaDeviceSetup(cameraId, outputs, template, configureParams)?.let { return it }
        }
        return querySupportViaDevice(dev, outputs, params)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun querySupportViaDeviceSetup(
        cameraId: String,
        outputs: List<OutputConfiguration>,
        template: Int,
        configureParams: CaptureRequest.Builder.() -> Unit,
    ): Boolean? {
        return try {
            val queryVersion = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.INFO_SESSION_CONFIGURATION_QUERY_VERSION)
                ?: Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            // При версии ≤ UPSIDE_DOWN_CAKE методы CameraDeviceSetup бросают UnsupportedOperationException
            if (queryVersion < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
            if (!manager.isCameraDeviceSetupSupported(cameraId)) return null
            val setup = manager.getCameraDeviceSetup(cameraId)
            // Session parameters строим builder'ом того же CameraDeviceSetup
            val params = setup.createCaptureRequest(template).apply(configureParams).build()
            setup.isSessionConfigurationSupported(queryConfig(outputs, params))
        } catch (e: UnsupportedOperationException) { null
        } catch (e: IllegalArgumentException) { false
        } catch (e: CameraAccessException) { null }
    }

    private fun querySupportViaDevice(
        dev: CameraDevice, outputs: List<OutputConfiguration>, params: CaptureRequest,
    ): Boolean? = try {
        dev.isSessionConfigurationSupported(queryConfig(outputs, params))
    } catch (e: UnsupportedOperationException) { null
    } catch (e: IllegalArgumentException) { false
    } catch (e: CameraAccessException) { null }

    /** SessionConfiguration только для проверки: колбэк не вызывается. */
    private fun queryConfig(outputs: List<OutputConfiguration>, params: CaptureRequest) =
        SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) = Unit
                override fun onConfigureFailed(session: CameraCaptureSession) = Unit
            }).apply { setSessionParameters(params) }

    private fun canMixProfiles(lens: LensDescriptor, a: Long, b: Long): Boolean {
        val drp = lens.dynamicRangeProfiles ?: return false
        return try { drp.getProfileCaptureRequestConstraints(a).let { it.isEmpty() || it.contains(b) } }
        catch (e: IllegalArgumentException) { false }
    }

    /* =========================================================================================
     *  3. Выбор размеров, fps и стабилизации
     * ========================================================================================= */

    private fun chooseGlInputSize(lens: LensDescriptor, spec: SessionSpec): Size {
        val sizes = lens.streamMap.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        require(sizes.isNotEmpty()) { "No SurfaceTexture sizes for ${lens.role}" }
        // Видео: сенсорный поток 16:9 (в портрете = 9:16 для Reels/TikTok, остальные форматы — кроп в GL).
        // Фото: 4:3 — максимальный FOV, 4:5 / 9:16 / 16:9 вырезаются из него.
        val (aspect, target, fps) = when (spec.mode) {
            CaptureMode.VIDEO -> Triple(16f / 9f, spec.videoResolution.size, spec.fps)
            CaptureMode.PHOTO -> Triple(4f / 3f, Size(1440, 1080), 30)
        }
        val maxFrameNs = 1_000_000_000L / fps + 500_000L
        val ok = sizes.filter {
            abs(it.width.toFloat() / it.height - aspect) < 0.01f &&
                lens.streamMap.getOutputMinFrameDuration(SurfaceTexture::class.java, it) <= maxFrameNs
        }
        return ok.firstOrNull { it == target }
            ?: ok.filter { it.width >= target.width }.minByOrNull { it.width.toLong() * it.height }
            ?: ok.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.maxBy { it.width.toLong() * it.height }.also {
                Log.w(TAG, "No ${aspect}@${fps}fps size; falling back to $it")
            }
    }

    /** ZSL: 4:3, ≤ 12.6 Мп (бинниг Quad Bayer Exmor T), 30 fps — чтобы кольцо успевало за превью. */
    private fun chooseZslSize(lens: LensDescriptor, format: Int): Size? {
        val sizes = lens.streamMap.getOutputSizes(format) ?: return null
        val fourByThree = sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.01f }
        val realtime = fourByThree.filter {
            it.width.toLong() * it.height <= 12_600_000L &&
                lens.streamMap.getOutputMinFrameDuration(format, it) <= 33_400_000L
        }
        return realtime.maxByOrNull { it.width.toLong() * it.height }
            ?: fourByThree.filter { it.width.toLong() * it.height <= 8_500_000L }.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun chooseFpsRange(lens: LensDescriptor, spec: SessionSpec): Range<Int> {
        val ranges = lens.aeFpsRanges
        return when (spec.mode) {
            // Видео: фиксированный fps → ровная каденция, без «дыхания» экспозиции
            CaptureMode.VIDEO -> ranges.firstOrNull { it.lower == spec.fps && it.upper == spec.fps }
                ?: ranges.filter { it.upper == spec.fps }.maxByOrNull { it.lower }
                ?: ranges.filter { it.upper <= spec.fps }.maxByOrNull { it.upper * 100 + it.lower }
                ?: Range(30, 30)
            // Фото: широкий диапазон (вплоть до 1/10–1/15 с) — лучше SNR в сумерках до включения Night
            CaptureMode.PHOTO -> ranges.filter { it.upper == 30 }.minByOrNull { it.lower }
                ?: ranges.maxByOrNull { it.upper } ?: Range(15, 30)
        }
    }

    private fun chooseStabilizationMode(lens: LensDescriptor, spec: SessionSpec): Int {
        val modes = lens.videoStabilizationModes
        return when (spec.mode) {
            // Фото: только OIS — полный FOV и совпадение кадра превью/ZSL
            CaptureMode.PHOTO -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            // Видео: EIS для превью И записи (наш GL-поток — preview-тип, режим ON на него может не действовать)
            CaptureMode.VIDEO -> when {
                modes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                modes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
        }
    }

    private fun templateFor(spec: SessionSpec) =
        if (spec.mode == CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW

    /* =========================================================================================
     *  4. Repeating request и управляющие параметры
     * ========================================================================================= */

    private val warnedPhysicalKeys = ConcurrentHashMap.newKeySet<String>()

    /**
     * Builder для линзы. Для скрытого физического модуля запрос создаётся через
     * createCaptureRequest(template, setOf(physicalId)) — только так доступен setPhysicalCameraKey().
     */
    private fun newRequest(dev: CameraDevice, template: Int, lens: LensDescriptor): CaptureRequest.Builder =
        lens.physicalId?.let { dev.createCaptureRequest(template, setOf(it)) } ?: dev.createCaptureRequest(template)

    /**
     * Ключ, относящийся к конкретному модулю (линза/сенсор).
     * Standalone-камера → обычный set(); скрытый модуль → setPhysicalCameraKey(), если ключ есть в
     * getAvailablePhysicalCameraRequestKeys(); иначе ключ НЕ ставится (значение из диапазона физического
     * модуля может быть недопустимо для логической камеры). Возвращает true, если ключ применён.
     */
    private fun <T : Any> CaptureRequest.Builder.setLensKey(
        lens: LensDescriptor, key: CaptureRequest.Key<T>, value: T,
    ): Boolean {
        val pid = lens.physicalId ?: run { set(key, value); return true }
        if (key in lens.physicalRequestKeys) { setPhysicalCameraKey(key, value, pid); return true }
        if (warnedPhysicalKeys.add("${key.name}@$pid")) {
            Log.w(TAG, "${key.name} не поддерживается как физический ключ для $pid — пропущен")
        }
        return false
    }

    /** Метаданные снимающего модуля: для скрытого — из physicalCameraTotalResults. */
    private fun lensResultOf(result: TotalCaptureResult, lens: LensDescriptor): CaptureResult =
        lens.physicalId?.let { result.physicalCameraTotalResults[it] } ?: result

    private fun applyBaseControls(b: CaptureRequest.Builder, a: Active, c: Controls) {
        val lens = a.lens
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, a.fpsRange)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.aeCompIndex)
        if (lens.zoomViaPhysicalKey) {
            b.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, c.zoomRatio, lens.physicalId!!)
        } else {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, c.zoomRatio)
        }
        c.focalLengthMm?.let { b.setLensKey(lens, CaptureRequest.LENS_FOCAL_LENGTH, it) }

        // AF: непрерывный «видео»-режим — плавный, без рысканья; фото — быстрый CAF.
        val af = when {
            a.spec.mode == CaptureMode.VIDEO && lens.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            lens.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            lens.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> CameraMetadata.CONTROL_AF_MODE_OFF
        }
        b.set(CaptureRequest.CONTROL_AF_MODE, af)

        // Гибридная стабилизация: OIS (оптика) + EIS (HAL)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, a.stabilizationMode)
        if (lens.oisAvailable) {
            val oisOn = a.spec.hybridOisEis || a.stabilizationMode == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            b.setLensKey(lens, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (oisOn) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }

        // Лица: FULL даёт координаты глаз (Eye AF), SIMPLE — только рамку лица
        val fd = when {
            lens.faceDetectModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) ->
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
            lens.faceDetectModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
            else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
        }
        b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, fd)

        // Без агрессивного шарпа Sony: микроконтраст делает шейдер / merge-движок
        b.set(CaptureRequest.EDGE_MODE, when {
            !a.spec.hardwareSharpening && lens.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF) -> CameraMetadata.EDGE_MODE_OFF
            lens.edgeModes.contains(CameraMetadata.EDGE_MODE_FAST) -> CameraMetadata.EDGE_MODE_FAST
            else -> CameraMetadata.EDGE_MODE_OFF
        })
        // Фото: минимальный NR — шум убирает многокадровое слияние. Видео: FAST (HQ может ронять fps).
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, when {
            a.spec.mode == CaptureMode.PHOTO && a.spec.multiFrameMerge &&
                lens.noiseReductionModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) ->
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            lens.noiseReductionModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) ->
                CameraMetadata.NOISE_REDUCTION_MODE_FAST
            else -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
        })

        if (lens.maxAfRegions > 0) c.afRegions?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        if (lens.maxAeRegions > 0) c.aeRegions?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
    }

    private fun applyRepeating() {
        val a = active ?: return
        try {
            val b = newRequest(a.device, templateFor(a.spec), a.lens)
            b.addTarget(a.glSurface)
            a.zslReader?.let { b.addTarget(it.surface) }
            applyBaseControls(b, a, controls)
            a.session.setSingleRepeatingRequest(b.build(), cameraExecutor, repeatingCallback)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "setRepeatingRequest failed", e)
        } catch (e: IllegalStateException) {
            Log.d(TAG, "Session already closed while updating repeating request")
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            onFrameResult(result)
        }
    }

    private fun onFrameResult(result: TotalCaptureResult) {
        val a = active ?: return
        val lensResult = lensResultOf(result, a.lens)
        lastResult = lensResult
        a.zsl?.putResult(result)                       // timestamp/сопоставление — по логическому результату

        val iso = lensResult.get(CaptureResult.SENSOR_SENSITIVITY)
        val exp = lensResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        if (iso != null && exp != null && exp > 0) {
            val aperture = lensResult.get(CaptureResult.LENS_APERTURE) ?: a.lens.apertures.firstOrNull() ?: 1.9f
            val (ev100, night) = a.lowLight.update(iso, exp, aperture)
            _exposure.value = ExposureStats(
                iso = iso, exposureTimeNs = exp, aperture = aperture, sceneEv100 = ev100,
                oisActive = lensResult.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) ==
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
                videoStabilizationMode = lensResult.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                    ?: CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            if (a.spec.mode == CaptureMode.PHOTO && _nightMode.value != night) _nightMode.value = night
        }

        a.faceTracker.update(result, SystemClock.elapsedRealtimeNanos())?.let { regions ->
            controls = controls.copy(afRegions = regions.af, aeRegions = regions.ae)
            _focusRegion.value = regions.normalized
            applyRepeating()
        }
    }

    /* =========================================================================================
     *  5. Зум 0.7x / 1x / 2x / 3.5x–5.2x и экспокоррекция
     * ========================================================================================= */

    /**
     * @param zoom UI-зум относительно основной камеры (1.0 = 24 мм).
     * 0.7x → UW; 1x–3.49x → Wide (2x = кроп Exmor T); ≥ ~3.5x → перископ (85–125 мм, оптически).
     */
    suspend fun setUiZoom(zoom: Float): Unit = withContext(cameraDispatcher) {
        mutex.withLock {
            val a = active ?: return@withLock
            if (a.lens.role == LensRole.FRONT) { applyZoomWithinLens(a.lens, zoom); return@withLock }

            val inv = inventory
            val tele = inv.lenses[LensRole.TELEPHOTO]
            val teleMinUi = tele?.let { it.minEquivFocalMm / inv.baseEquivFocalMm } ?: Float.MAX_VALUE
            val stayOnTele = a.lens.role == LensRole.TELEPHOTO && zoom >= teleMinUi * 0.95f // гистерезис pinch
            val targetRole = when {
                zoom < 0.95f && inv.lenses.containsKey(LensRole.ULTRA_WIDE) -> LensRole.ULTRA_WIDE
                tele != null && (zoom >= teleMinUi || stayOnTele) -> LensRole.TELEPHOTO
                else -> LensRole.WIDE
            }
            if (targetRole != a.lens.role) {
                val spec = lastSpec ?: return@withLock
                val provider = lastProvider ?: return@withLock
                startSessionLocked(spec.copy(role = targetRole), provider)
            }
            active?.let { applyZoomWithinLens(it.lens, zoom) }
        }
    }

    private fun applyZoomWithinLens(lens: LensDescriptor, uiZoom: Float) {
        val targetEquiv = uiZoom * inventory.baseEquivFocalMm
        val (ratio, focal) = if (lens.hasContinuousOpticalZoom) {
            // Перископ: максимально оптически, остаток — CONTROL_ZOOM_RATIO
            val targetPhysical = targetEquiv / lens.cropFactor
            val f = lens.focalLengthsMm.lastOrNull { it <= targetPhysical + 1e-3f } ?: lens.focalLengthsMm.first()
            (targetEquiv / (f * lens.cropFactor)) to f
        } else {
            (targetEquiv / max(lens.minEquivFocalMm, 1f)) to null
        }
        val clamped = ratio.coerceIn(lens.zoomRatioRange.lower, lens.zoomRatioRange.upper)
        controls = controls.copy(zoomRatio = clamped, focalLengthMm = focal)
        _uiZoom.value = clamped * (focal?.times(lens.cropFactor) ?: lens.minEquivFocalMm) / inventory.baseEquivFocalMm
        active?.faceTracker?.reset()
        applyRepeating()
    }

    suspend fun switchFacing(): Unit = withContext(cameraDispatcher) {
        mutex.withLock {
            val spec = lastSpec ?: return@withLock
            val provider = lastProvider ?: return@withLock
            val newRole = if (spec.role == LensRole.FRONT) LensRole.WIDE else LensRole.FRONT
            if (!inventory.lenses.containsKey(newRole)) return@withLock
            startSessionLocked(spec.copy(role = newRole), provider)
            active?.let { applyZoomWithinLens(it.lens, 1f) }
        }
    }

    /** Свайп-ползунок EV: значение в стопах, квантуется по шагу HAL (обычно 1/3 или 1/6 EV). */
    fun setExposureBias(ev: Float) {
        val lens = active?.lens ?: return
        val step = lens.aeCompensationStep.toFloat().takeIf { it > 0f } ?: return
        val idx = (ev / step).roundToInt().coerceIn(lens.aeCompensationRange.lower, lens.aeCompensationRange.upper)
        if (idx == controls.aeCompIndex) return
        controls = controls.copy(aeCompIndex = idx)
        applyRepeating()
    }

    /* =========================================================================================
     *  6. Съёмка: ZSL + HDR-брекетинг / автоматическая ночная серия
     * ========================================================================================= */

    private data class ExposurePlan(val ev: Float, val exposureNs: Long, val iso: Int, val frameDurationNs: Long)

    suspend fun captureStill(): FrameBundle = withContext(cameraDispatcher) {
        val a = active ?: throw IllegalStateException("No active session")
        check(a.spec.mode == CaptureMode.PHOTO) { "captureStill() requires PHOTO mode" }
        val zsl = a.zsl ?: throw IllegalStateException("ZSL is not configured for this session")
        val base = lastResult ?: throw IllegalStateException("No AE result yet")
        val t0 = base.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 33_000_000L
        val iso0 = base.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val night = _nightMode.value
        val pressTs = if (a.lens.timestampIsRealtime) SystemClock.elapsedRealtimeNanos() else null

        // Без движка слияния: один ZSL-кадр, ближайший к нажатию, без брекетинга
        if (!a.spec.multiFrameMerge) {
            val single = zsl.takeNearest(1, pressTs)
                .map { (img, res) -> CapturedFrame(img, res, 0f, isZsl = true, physicalId = a.lens.physicalId) }
            check(single.isNotEmpty()) { "ZSL buffer is empty" }
            return@withContext FrameBundle(
                lens = a.lens, isNight = night, format = a.zslFormat ?: ImageFormat.YUV_420_888,
                transfer = if (a.zslFormat == ImageFormat.YCBCR_P010) InputTransfer.HLG_BT2020 else InputTransfer.SDR_BT709,
                reference = single.first(), frames = single, zoomRatio = controls.zoomRatio,
            )
        }

        // 1) Кадры «из прошлого» — нулевая задержка затвора
        val zslFrames = zsl.takeNearest(if (night) 1 else ZSL_FRAMES, pressTs)
            .map { (img, res) -> CapturedFrame(img, res, 0f, isZsl = true, physicalId = a.lens.physicalId) }

        // 2) Добор серии с ручной экспозицией (если HAL поддерживает MANUAL_SENSOR)
        val plans: List<ExposurePlan> = when {
            !a.lens.manualSensor -> emptyList()
            night -> {
                val handheld = handheldLimitNs(a.lens)
                val ev = a.lowLight.lastEv100
                val n = if (ev < 1f) NIGHT_FRAMES_DARK else NIGHT_FRAMES
                List(n) { planFor(a, t0, iso0, 0f, preferredExposureNs = handheld, maxExposureNs = handheld) } +
                    planFor(a, t0, iso0, -1.5f, maxExposureNs = handheld)       // защита ламп/неба
            }
            else -> listOf(
                planFor(a, t0, iso0, -2f), planFor(a, t0, iso0, -2f),             // светá
                planFor(a, t0, iso0, +1f, maxExposureNs = handheldLimitNs(a.lens)) // тени
            )
        }
        val bracket = if (plans.isNotEmpty()) runBurst(a, plans) else emptyList()

        val all = (zslFrames + bracket).sortedBy { it.timestampNs }
        val reference = zslFrames.minByOrNull { f -> pressTs?.let { abs(f.timestampNs - it) } ?: -f.timestampNs }
            ?: bracket.filter { it.evOffset == 0f }.minByOrNull { it.exposureTimeNs * it.iso }
        FrameBundle(
            lens = a.lens, isNight = night, format = a.zslFormat ?: ImageFormat.YUV_420_888,
            transfer = if (a.zslFormat == ImageFormat.YCBCR_P010) InputTransfer.HLG_BT2020 else InputTransfer.SDR_BT709,
            reference = reference, frames = all, zoomRatio = controls.zoomRatio,
        )
    }

    /** Правило «1/фокусное» с поправкой на OIS. */
    private fun handheldLimitNs(lens: LensDescriptor): Long {
        val baseMs = if (lens.oisAvailable) 125.0 else 50.0
        val scale = min(1.0, inventory.baseEquivFocalMm.toDouble() / max(lens.minEquivFocalMm, 1f))
        return (max(baseMs * scale, 16.6) * 1_000_000).roundToLong()
    }

    private fun planFor(
        a: Active, t0: Long, iso0: Int, ev: Float,
        preferredExposureNs: Long? = null, maxExposureNs: Long = Long.MAX_VALUE,
    ): ExposurePlan {
        val lens = a.lens
        val tMin = lens.exposureTimeRange?.lower ?: 100_000L
        val tMax = min(lens.exposureTimeRange?.upper ?: 250_000_000L, maxExposureNs)
        val isoR = lens.sensitivityRange ?: Range(50, 3200)
        val target = t0.toDouble() * iso0 * 2.0.pow(ev.toDouble())       // экспозиционное «произведение»

        var t = (preferredExposureNs?.toDouble() ?: (t0 * 2.0.pow(ev.toDouble()))).roundToLong().coerceIn(tMin, tMax)
        val iso = (target / t).roundToInt().coerceIn(isoR.lower, isoR.upper)
        t = (target / iso).roundToLong().coerceIn(tMin, tMax)               // добор временем, если ISO упёрлось
        return ExposurePlan(ev, t, iso, max(t, a.zslMinFrameDurationNs))
    }

    private suspend fun runBurst(a: Active, plans: List<ExposurePlan>): List<CapturedFrame> {
        val zsl = a.zsl ?: return emptyList()
        val reader = a.zslReader ?: return emptyList()
        val expected = ConcurrentHashMap<Long, ExposurePlan>()
        val done = CompletableDeferred<Unit>()
        val finished = AtomicInteger(0)
        val c = controls

        val requests = plans.map { p ->
            newRequest(a.device, CameraDevice.TEMPLATE_PREVIEW, a.lens).apply {
                addTarget(reader.surface)
                applyBaseControls(this, a, c)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)   // логический ключ
                // Значения для снимающего модуля (manualSensor гарантирует, что ключи физически доступны)
                setLensKey(a.lens, CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs)
                setLensKey(a.lens, CaptureRequest.SENSOR_SENSITIVITY, p.iso)
                setLensKey(a.lens, CaptureRequest.SENSOR_FRAME_DURATION, p.frameDurationNs)
                if (a.lens.physicalId != null) {
                    // При AE_MODE_OFF логической камере тоже нужны допустимые ручные значения — в её диапазонах
                    val tR = a.lens.requestExposureTimeRange
                    val sR = a.lens.requestSensitivityRange
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, tR?.let { p.exposureNs.coerceIn(it.lower, it.upper) } ?: p.exposureNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, sR?.let { p.iso.coerceIn(it.lower, it.upper) } ?: p.iso)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, p.frameDurationNs)
                }
                set(CaptureRequest.CONTROL_AWB_LOCK, true)   // одинаковый WB во всей серии
                setTag(p)
            }.build()
        }

        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                zsl.pin(timestamp)
                expected[timestamp] = r.tag as ExposurePlan
            }
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                zsl.putResult(result)
                if (finished.incrementAndGet() == plans.size) done.complete(Unit)
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                Log.w(TAG, "Burst frame failed: reason=${failure.reason}")
                if (finished.incrementAndGet() == plans.size) done.complete(Unit)
            }
        }

        a.session.captureBurstRequests(requests, cameraExecutor, callback)
        val timeoutMs = plans.sumOf { it.frameDurationNs } / 1_000_000L + 2_000L
        if (withTimeoutOrNull(timeoutMs) { done.await() } == null) Log.w(TAG, "Burst timed out after $timeoutMs ms")

        // Image приходит в ImageReader чуть позже TotalCaptureResult — дожидаемся сопоставления по timestamp
        val frames = mutableListOf<CapturedFrame>()
        val pending = HashMap(expected)
        val deadline = SystemClock.uptimeMillis() + 1_000L
        while (pending.isNotEmpty() && SystemClock.uptimeMillis() < deadline) {
            val iter = pending.entries.iterator()
            while (iter.hasNext()) {
                val (ts, plan) = iter.next()
                val taken = zsl.takeExact(ts) ?: continue
                frames += CapturedFrame(taken.first, taken.second, plan.ev, isZsl = false, physicalId = a.lens.physicalId)
                iter.remove()
            }
            if (pending.isNotEmpty()) delay(4)
        }
        pending.keys.forEach { zsl.unpin(it) }
        if (pending.isNotEmpty()) Log.w(TAG, "${pending.size} burst frame(s) never arrived")
        return frames
    }

    /* =========================================================================================
     *  7. Закрытие
     * ========================================================================================= */

    private suspend fun closeSessionLocked() {
        val a = active ?: return
        active = null
        try { a.session.stopRepeating(); a.session.abortCaptures() } catch (e: Exception) { Log.d(TAG, "stopRepeating: ${e.message}") }
        a.session.close()
        withTimeoutOrNull(1_000L) { a.sessionClosed.await() }
        a.zsl?.close()
        a.zslReader?.close()
        _focusRegion.value = null
    }

    private fun closeDeviceLocked() {
        device?.close()
        device = null
    }

    suspend fun stop(): Unit = withContext(cameraDispatcher) {
        mutex.withLock { closeSessionLocked(); closeDeviceLocked(); _state.value = ControllerState.Idle }
    }

    override fun close() {
        runBlocking { withTimeoutOrNull(2_000L) { stop() } }
        scope.cancel()
        cameraThread.quitSafely()
        zslThread.quitSafely()
    }

    companion object {
        const val ZSL_RING_CAPACITY = 6
        const val ZSL_FRAMES = 4
        const val MAX_BURST_FRAMES = 10
        const val NIGHT_FRAMES = 6
        const val NIGHT_FRAMES_DARK = 9

        private fun errorName(e: Int) = when (e) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "IN_USE"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "DISABLED"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "DEVICE"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "SERVICE"
            else -> "UNKNOWN($e)"
        }
    }
}

/* =============================================================================================
 *  ZSL ring buffer: Image + TotalCaptureResult, сопоставление по SENSOR_TIMESTAMP
 * ============================================================================================= */

internal class ZslRingBuffer(private val capacity: Int) : AutoCloseable {
    private val lock = Any()
    private val ring = ArrayDeque<Image>()
    private val pinnedImages = HashMap<Long, Image>()
    private val pinned = HashSet<Long>()
    private val results = LinkedHashMap<Long, TotalCaptureResult>()
    @Volatile private var closed = false

    fun onImageAvailable(reader: ImageReader) {
        val img = try { reader.acquireNextImage() } catch (e: IllegalStateException) {
            Log.w(TAG, "ZSL: maxImages reached (frames held by merge engine) — dropping"); null
        } ?: return
        synchronized(lock) {
            if (closed) { img.close(); return }
            if (img.timestamp in pinned) { pinnedImages[img.timestamp] = img; return }
            ring.addLast(img)
            while (ring.size > capacity) {
                val old = ring.removeFirst()
                if (old.timestamp in pinned) pinnedImages[old.timestamp] = old else old.close()
            }
        }
    }

    fun putResult(result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        synchronized(lock) {
            results[ts] = result
            while (results.size > capacity * 6) results.remove(results.keys.first())
        }
    }

    fun pin(ts: Long) {
        synchronized(lock) {
            pinned += ts
            val early = ring.firstOrNull { it.timestamp == ts }
            if (early != null) { ring.remove(early); pinnedImages[ts] = early }
        }
    }

    fun unpin(ts: Long) {
        synchronized(lock) { pinned -= ts; pinnedImages.remove(ts)?.close() }
    }

    /** Забирает кадр серии по точному timestamp (Image + результат). Владение передаётся вызывающему. */
    fun takeExact(ts: Long): Pair<Image, TotalCaptureResult>? = synchronized(lock) {
        val res = results[ts] ?: return null
        val img = pinnedImages.remove(ts) ?: ring.firstOrNull { it.timestamp == ts }?.also { ring.remove(it) } ?: return null
        pinned -= ts
        results.remove(ts)
        img to res
    }

    /** N кадров, ближайших к моменту нажатия (или последних), у которых уже есть метаданные. */
    fun takeNearest(count: Int, pressTs: Long?): List<Pair<Image, TotalCaptureResult>> = synchronized(lock) {
        val withMeta = ring.filter { results.containsKey(it.timestamp) }
        val chosen = (if (pressTs != null) withMeta.sortedBy { abs(it.timestamp - pressTs) } else withMeta.reversed())
            .take(count)
        chosen.forEach { ring.remove(it) }
        chosen.sortedBy { it.timestamp }.map { it to results.remove(it.timestamp)!! }
    }

    override fun close() = synchronized(lock) {
        closed = true
        ring.forEach { it.close() }; ring.clear()
        pinnedImages.values.forEach { it.close() }; pinnedImages.clear()
        pinned.clear(); results.clear()
    }
}

/* =============================================================================================
 *  Face / Eye AF: сглаживание, гистерезис, плавный AE по лицу
 * ============================================================================================= */

internal class FaceFocusTracker(private val lens: LensDescriptor) {
    class Regions(val af: Array<MeteringRectangle>?, val ae: Array<MeteringRectangle>?, val normalized: RectF?)

    // Лица и регионы — в координатах активной матрицы устройства запроса (логической камеры для скрытого модуля)
    private val w = lens.requestActiveArray.width().toFloat()
    private val h = lens.requestActiveArray.height().toFloat()
    private var smoothed: RectF? = null
    private var emitted: RectF? = null
    private var smoothedFace: RectF? = null
    private var lastSeenNs = 0L
    private var lastEmitNs = 0L

    fun reset() { smoothed = null; emitted = null; smoothedFace = null }

    /** null — регионы не изменились; Regions(null, null, null) — лицо потеряно, вернуться к CAF по центру. */
    fun update(result: TotalCaptureResult, nowNs: Long): Regions? {
        if (lens.maxAfRegions == 0 && lens.maxAeRegions == 0) return null
        val faces: Array<Face> = result.get(CaptureResult.STATISTICS_FACES) ?: emptyArray()
        val face = faces.filter { it.score >= 50 }.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() * it.score }

        if (face == null) {
            if (emitted != null && nowNs - lastSeenNs > LOST_TIMEOUT_NS) {
                reset(); lastEmitNs = nowNs
                return Regions(null, null, null)
            }
            return null
        }
        lastSeenNs = nowNs

        val fb = face.bounds
        val eyes = run {
            val l = face.leftEyePosition; val r = face.rightEyePosition
            if (l != null && r != null) {
                val cx = (l.x + r.x) / 2f; val cy = (l.y + r.y) / 2f
                val size = max(hypot((l.x - r.x).toFloat(), (l.y - r.y).toFloat()) * 1.3f, fb.width() * 0.35f)
                RectF(cx - size / 2, cy - size / 3, cx + size / 2, cy + size / 3)
            } else {
                // Нет landmark'ов (SIMPLE) — зона глаз ≈ 40% высоты лица от верха
                val cy = fb.top + fb.height() * 0.4f
                RectF(fb.left + fb.width() * 0.2f, cy - fb.height() * 0.15f, fb.right - fb.width() * 0.2f, cy + fb.height() * 0.15f)
            }
        }
        smoothed = ema(smoothed, eyes)
        smoothedFace = ema(smoothedFace, RectF(fb))
        val s = smoothed!!

        val prev = emitted
        val moved = prev == null ||
            abs(s.centerX() - prev.centerX()) > w * 0.03f || abs(s.centerY() - prev.centerY()) > h * 0.03f ||
            abs(s.width() - prev.width()) > prev.width() * 0.15f
        if (!moved || nowNs - lastEmitNs < MIN_UPDATE_INTERVAL_NS) return null

        emitted = RectF(s); lastEmitNs = nowNs
        val af = arrayOf(MeteringRectangle(clampRect(s), MeteringRectangle.METERING_WEIGHT_MAX))
        val fr = smoothedFace!!
        val aeRect = RectF(fr.centerX() - fr.width() * 0.65f, fr.centerY() - fr.height() * 0.65f,
            fr.centerX() + fr.width() * 0.65f, fr.centerY() + fr.height() * 0.65f)
        val ae = arrayOf(MeteringRectangle(clampRect(aeRect), 800))
        val norm = RectF(fr.left / w, fr.top / h, fr.right / w, fr.bottom / h)
        return Regions(if (lens.maxAfRegions > 0) af else null, if (lens.maxAeRegions > 0) ae else null, norm)
    }

    private fun ema(prev: RectF?, cur: RectF): RectF = if (prev == null) RectF(cur) else RectF(
        prev.left + (cur.left - prev.left) * ALPHA, prev.top + (cur.top - prev.top) * ALPHA,
        prev.right + (cur.right - prev.right) * ALPHA, prev.bottom + (cur.bottom - prev.bottom) * ALPHA,
    )

    private fun clampRect(r: RectF): Rect {
        val l = r.left.coerceIn(0f, w - 2f).toInt(); val t = r.top.coerceIn(0f, h - 2f).toInt()
        val rr = r.right.coerceIn(l + 1f, w - 1f).toInt(); val b = r.bottom.coerceIn(t + 1f, h - 1f).toInt()
        return Rect(l, t, rr, b)
    }

    private companion object {
        const val ALPHA = 0.3f
        const val MIN_UPDATE_INTERVAL_NS = 120_000_000L
        const val LOST_TIMEOUT_NS = 600_000_000L
    }
}

/* =============================================================================================
 *  Auto Night: EV100 сцены из ISO / выдержки / диафрагмы, скользящее среднее + гистерезис
 * ============================================================================================= */

internal class LowLightDetector {
    private val window = FloatArray(20)
    private var count = 0
    private var index = 0
    private var active = false
    var lastEv100 = 10f
        private set

    /** EV100 = log2(N²/t) − log2(ISO/100). ~3 EV — сумерки/тёмная комната, ~8 — светлый интерьер. */
    fun update(iso: Int, exposureNs: Long, aperture: Float): Pair<Float, Boolean> {
        val t = exposureNs / 1e9
        val ev = (log2(aperture.toDouble() * aperture / t) - log2(iso / 100.0)).toFloat()
        window[index] = ev; index = (index + 1) % window.size; count = min(count + 1, window.size)
        val avg = window.take(count).average().toFloat()
        lastEv100 = avg
        if (count == window.size) {
            if (!active && avg < ENTER_EV) active = true
            else if (active && avg > EXIT_EV) active = false
        }
        return avg to active
    }

    private companion object {
        const val ENTER_EV = 3.0f
        const val EXIT_EV = 4.5f
    }
}
