package com.xperia.iphonecam.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xperia.iphonecam.camera.VideoResolution
import com.xperia.iphonecam.gl.GlPipeline
import com.xperia.iphonecam.video.VideoRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Связывает GL-конвейер и VideoRecorder; битрейты — под Instagram/TikTok. */
class RecordingHolder(private val context: Context, private val gl: GlPipeline) {

    var isRecording by mutableStateOf(false)
        private set

    private var recorder: VideoRecorder? = null

    suspend fun start(resolution: VideoResolution, fps: Int): Boolean = withContext(Dispatchers.IO) {
        if (recorder != null) return@withContext true
        val size = gl.encoderSizeFor(if (resolution == VideoResolution.UHD) 2160 else 1080)
        val bitrate = when {
            resolution == VideoResolution.UHD && fps > 30 -> 60_000_000
            resolution == VideoResolution.UHD -> 45_000_000
            fps > 30 -> 30_000_000
            else -> 20_000_000
        }
        val audio = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val rec = VideoRecorder(context, size.width, size.height, fps, bitrate, audio)
        try {
            val surface = rec.prepare()
            rec.start()                                   // кодер запущен до первого кадра из GL
            gl.attachEncoder(surface, size.width, size.height)
            recorder = rec
            withContext(Dispatchers.Main) { isRecording = true }
            true
        } catch (e: Exception) {
            Log.e("XperiaRec", "start failed", e)
            runCatching { gl.detachEncoder() }
            runCatching { rec.stop() }
            false
        }
    }

    suspend fun stop(): Uri? = withContext(Dispatchers.IO) {
        val rec = recorder ?: return@withContext null
        recorder = null
        gl.detachEncoder()
        val uri = runCatching { rec.stop() }.getOrNull()
        withContext(Dispatchers.Main) { isRecording = false }
        uri
    }
}
