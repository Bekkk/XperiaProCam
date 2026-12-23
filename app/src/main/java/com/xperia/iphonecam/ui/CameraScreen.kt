package com.xperia.iphonecam.ui

import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.xperia.iphonecam.camera.CaptureMode
import com.xperia.iphonecam.camera.ControllerState
import com.xperia.iphonecam.camera.LensRole
import com.xperia.iphonecam.camera.SessionSpec
import com.xperia.iphonecam.camera.VideoResolution
import com.xperia.iphonecam.camera.XperiaCameraController
import com.xperia.iphonecam.gl.FrameAspect
import com.xperia.iphonecam.gl.GlPipeline
import com.xperia.iphonecam.photo.PhotoMergeEngine
import com.xperia.iphonecam.photo.PhotoSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val Accent = Color(0xFFFFC94A)

@Composable
fun CameraScreen(
    controller: XperiaCameraController,
    gl: GlPipeline,
    recording: RecordingHolder,
    epoch: Int,
) {
    val context = LocalContext.current
    val mergeEngine = remember { PhotoMergeEngine(context.applicationContext) }
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(CaptureMode.PHOTO) }
    var aspect by remember { mutableStateOf(FrameAspect.R9_16) }
    var resolution by remember { mutableStateOf(VideoResolution.FHD) }
    var fps by remember { mutableIntStateOf(30) }
    var front by remember { mutableStateOf(false) }
    var ev by remember { mutableFloatStateOf(0f) }
    var wb by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    val state by controller.state.collectAsState()
    val night by controller.nightMode.collectAsState()
    val uiZoom by controller.uiZoom.collectAsState()
    val presets = remember { runCatching { controller.inventory.zoomPresets }.getOrDefault(listOf(1f, 2f)) }

    LaunchedEffect(aspect) { gl.aspect = aspect }
    LaunchedEffect(ev) { controller.setExposureBias(ev) }
    LaunchedEffect(wb) { gl.look = gl.look.copy(temperature = wb) }
    LaunchedEffect(state) {
        (state as? ControllerState.Running)?.let { gl.inputTransfer = it.transfer }
        (state as? ControllerState.Error)?.let { status = "Камера: ${it.message}" }
    }
    LaunchedEffect(status) {
        if (status != null) { delay(2500); status = null }
    }

    // (Пере)запуск сессии: возврат в приложение, смена режима/разрешения/fps/камеры
    LaunchedEffect(epoch, mode, resolution, fps, front) {
        val spec = SessionSpec(
            role = if (front) LensRole.FRONT else LensRole.WIDE,
            mode = mode,
            videoResolution = resolution,
            fps = fps,
            prefer10BitHlg = mode == CaptureMode.VIDEO,      // видео: HLG10 → шейдер → SDR Rec.709
            hardwareSharpening = false,                      // микроконтраст делает photo_finish.frag / видео-шейдер
            multiFrameMerge = mode == CaptureMode.PHOTO,     // фото: ZSL + брекетинг → PhotoMergeEngine
        )
        try {
            controller.startSession(spec, gl.inputSurfaceProvider)
        } catch (e: Exception) {
            status = "Не удалось открыть камеру: ${e.message}"
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = Unit
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            gl.setPreviewSurface(holder.surface, width, height)
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            gl.clearPreviewSurface()
                        }
                    })
                }
            },
        )

        // ---------- Верхняя панель ----------
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Chip(aspect.label) {
                val all = FrameAspect.entries
                aspect = all[(all.indexOf(aspect) + 1) % all.size]
            }
            if (night && mode == CaptureMode.PHOTO) Chip("Мало света", highlighted = true) {}
            if (mode == CaptureMode.VIDEO) {
                val label = (if (resolution == VideoResolution.UHD) "4K" else "HD") + " · $fps"
                Chip(label, enabled = !recording.isRecording) {
                    // HD30 → HD60 → 4K30 → 4K60
                    when {
                        resolution == VideoResolution.FHD && fps == 30 -> fps = 60
                        resolution == VideoResolution.FHD -> { resolution = VideoResolution.UHD; fps = 30 }
                        fps == 30 -> fps = 60
                        else -> { resolution = VideoResolution.FHD; fps = 30 }
                    }
                }
            }
        }

        // ---------- Нижняя панель (управление одной рукой) ----------
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Color(0x99000000)).navigationBarsPadding().padding(bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            status?.let {
                Text(it, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            }
            LabeledSlider("EV ${"%+.1f".format(ev)}", ev, -2f..2f) { ev = it }
            LabeledSlider("WB ${if (wb > 0.05f) "теплее" else if (wb < -0.05f) "холоднее" else "авто"}", wb, -1f..1f) {
                wb = it
            }

            if (!front) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    presets.forEach { z ->
                        val selected = abs(uiZoom - z) < 0.06f
                        ZoomPill(z, selected) { scope.launch { runCatching { controller.setUiZoom(z) } } }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(24.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                ModeLabel("ФОТО", mode == CaptureMode.PHOTO, enabled = !recording.isRecording) { mode = CaptureMode.PHOTO }
                ModeLabel("ВИДЕО", mode == CaptureMode.VIDEO, enabled = true) { mode = CaptureMode.VIDEO }
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(52.dp))
                ShutterButton(mode, recording.isRecording, busy) {
                    if (mode == CaptureMode.PHOTO) {
                        if (busy) return@ShutterButton
                        busy = true
                        scope.launch {
                            try {
                                val bundle = controller.captureStill()
                                status = "Обработка…"
                                val uri = withContext(Dispatchers.Default) {
                                    bundle.use { b ->
                                        try {
                                            val merged = mergeEngine.process(b, aspect)
                                            PhotoSaver.saveMerged(context, b, merged.bitmap).also { merged.bitmap.recycle() }
                                        } catch (e: Exception) {
                                            // Резервный путь: один ZSL-кадр — снимок не теряется
                                            Log.w("CameraScreen", "Merge failed, saving single frame", e)
                                            PhotoSaver.save(context, b, aspect)
                                        }
                                    }
                                }
                                status = if (uri != null) "Фото сохранено" else "Не удалось сохранить фото"
                            } catch (e: Exception) {
                                status = "Ошибка съёмки: ${e.message}"
                            } finally {
                                busy = false
                            }
                        }
                    } else {
                        scope.launch {
                            if (recording.isRecording) {
                                val uri = recording.stop()
                                status = if (uri != null) "Видео сохранено" else "Видео не сохранено"
                            } else if (!recording.start(resolution, fps)) {
                                status = "Не удалось начать запись"
                            }
                        }
                    }
                }
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(Color(0x33FFFFFF))
                        .clickable(enabled = !recording.isRecording) { front = !front },
                    contentAlignment = Alignment.Center,
                ) { Text("⟲", color = Color.White, fontSize = 24.sp) }
            }
        }
    }
}

@Composable
private fun Chip(text: String, highlighted: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(14.dp))
            .background(if (highlighted) Accent else Color(0x66000000))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, color = if (highlighted) Color.Black else Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, fontSize = 12.sp, modifier = Modifier.width(96.dp))
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
        )
    }
}

@Composable
private fun ZoomPill(zoom: Float, selected: Boolean, onClick: () -> Unit) {
    val text = if (zoom < 1f) "%.1f".format(zoom).removePrefix("0") else "%.1f".format(zoom).removeSuffix(".0")
    Box(
        Modifier.size(44.dp).clip(CircleShape)
            .background(if (selected) Color(0xCC000000) else Color(0x66000000))
            .border(1.dp, if (selected) Accent else Color.Transparent, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (selected) "$text×" else text,
            color = if (selected) Accent else Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ModeLabel(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (selected) Accent else Color.White,
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick).padding(4.dp),
    )
}

@Composable
private fun ShutterButton(mode: CaptureMode, isRecording: Boolean, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val inner = when {
            mode == CaptureMode.VIDEO && isRecording -> Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(Color.Red)
            mode == CaptureMode.VIDEO -> Modifier.size(60.dp).clip(CircleShape).background(Color.Red)
            busy -> Modifier.size(60.dp).clip(CircleShape).background(Color.Gray)
            else -> Modifier.size(60.dp).clip(CircleShape).background(Color.White)
        }
        Box(inner)
    }
}
