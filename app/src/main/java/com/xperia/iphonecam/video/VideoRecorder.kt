package com.xperia.iphonecam.video

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val TAG = "XperiaRec"

/**
 * H.264 High Profile + AAC-LC → MP4 (MediaStore, Movies/XperiaProCam).
 * Цвет помечен как BT.709 / SDR / limited range — соцсети не принимают ролик за HDR.
 * Ключевой кадр каждую секунду.
 */
class VideoRecorder(
    private val context: Context,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val withAudio: Boolean,
) {
    private lateinit var videoCodec: MediaCodec
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private lateinit var muxer: MediaMuxer
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null

    private val muxLock = ReentrantLock()
    private val muxReady = muxLock.newCondition()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private var samplesWritten = 0L
    private val lastPtsUs = LongArray(2) { -1L }

    @Volatile private var recording = false
    private var startUs = 0L
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    /** Готовит кодеры и файл; возвращает входную поверхность видеокодера для GL. */
    fun prepare(): Surface {
        videoCodec = createVideoEncoder()
        val surface = videoCodec.createInputSurface()
        if (withAudio) setupAudio()

        val name = "XPC_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/XperiaProCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("MediaStore insert failed")
        uri = target
        val fd = resolver.openFileDescriptor(target, "rw") ?: throw IllegalStateException("Cannot open $target")
        pfd = fd
        muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        return surface
    }

    fun start() {
        startUs = System.nanoTime() / 1000
        recording = true
        videoCodec.start()
        videoThread = Thread({ drainVideo() }, "XperiaRecVideo").apply { start() }
        audioCodec?.let { codec ->
            codec.start()
            audioRecord?.startRecording()
            audioThread = Thread({ audioLoop(codec) }, "XperiaRecAudio").apply { start() }
        }
    }

    /** Останавливает запись и возвращает Uri файла (null — файл пустой и удалён). Блокирующий вызов. */
    fun stop(): Uri? {
        recording = false
        runCatching { videoCodec.signalEndOfInputStream() }
        audioThread?.join(3000)
        videoThread?.join(3000)

        runCatching { videoCodec.stop() }; runCatching { videoCodec.release() }
        audioCodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        audioRecord?.let { runCatching { it.stop() }; it.release() }

        val ok = muxLock.withLock {
            val started = muxerStarted
            if (started) runCatching { muxer.stop() }.onFailure { Log.w(TAG, "muxer.stop", it) }
            runCatching { muxer.release() }
            started && samplesWritten > 0
        }
        runCatching { pfd?.close() }

        val target = uri ?: return null
        val resolver = context.contentResolver
        return if (ok) {
            resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            target
        } else {
            resolver.delete(target, null, null)
            null
        }
    }

    /* ------------------------------------------------------------------------------------------ */

    private fun createVideoEncoder(): MediaCodec {
        val level = when {
            width * height > 1920 * 1088 && fps > 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            width * height > 1920 * 1088 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            fps > 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
        }
        fun format(withProfile: Boolean) =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                if (withProfile) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, level)
                }
            }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "High profile rejected, falling back to default profile", e)
            codec.reset()
            codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO проверяется до создания рекордера
    private fun setupAudio() {
        val sampleRate = 48_000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { Log.w(TAG, "AudioRecord unsupported"); return }
        val record = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER, sampleRate, channelMask,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 4, 16_384),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord init failed"); record.release(); return
        }
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioRecord = record
        audioCodec = codec
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        var eosDeadline = Long.MAX_VALUE
        while (true) {
            if (!recording && eosDeadline == Long.MAX_VALUE) eosDeadline = System.nanoTime() + 2_000_000_000L
            if (System.nanoTime() > eosDeadline) { Log.w(TAG, "Video EOS timeout"); break }
            val idx = try { videoCodec.dequeueOutputBuffer(info, 10_000) } catch (e: IllegalStateException) { break }
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(isVideo = true, videoCodec.outputFormat)
                idx >= 0 -> {
                    val buf = videoCodec.getOutputBuffer(idx)
                    if (buf != null) writeSample(isVideo = true, buf, info)
                    videoCodec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    private fun audioLoop(codec: MediaCodec) {
        val record = audioRecord ?: return
        val bytesPerSecond = 48_000 * 2 * 2
        while (recording) {
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val read = record.read(inBuf, minOf(inBuf.capacity(), 8192))
                    val size = maxOf(read, 0)
                    // PTS начала буфера в тех же часах, что и видео (System.nanoTime)
                    val ptsUs = System.nanoTime() / 1000 - size * 1_000_000L / bytesPerSecond
                    codec.queueInputBuffer(inIdx, 0, size, ptsUs, 0)
                } else {
                    codec.queueInputBuffer(inIdx, 0, 0, System.nanoTime() / 1000, 0)
                }
            }
            drainAudio(codec, endOfStream = false)
        }
        val eosIdx = codec.dequeueInputBuffer(50_000)
        if (eosIdx >= 0) codec.queueInputBuffer(eosIdx, 0, 0, System.nanoTime() / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drainAudio(codec, endOfStream = true)
    }

    private fun drainAudio(codec: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || System.nanoTime() > deadline) return
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(isVideo = false, codec.outputFormat)
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null) writeSample(isVideo = false, buf, info)
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** Добавляет дорожку; поток кодера ждёт, пока муксер не стартует (данные не теряются). */
    private fun addTrack(isVideo: Boolean, format: MediaFormat) {
        muxLock.withLock {
            if (isVideo) videoTrack = muxer.addTrack(format) else audioTrack = muxer.addTrack(format)
            val audioReady = audioCodec == null || audioTrack >= 0
            if (videoTrack >= 0 && audioReady && !muxerStarted) {
                muxer.start()
                muxerStarted = true
                muxReady.signalAll()
            }
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!muxerStarted && recording && System.nanoTime() < deadline) {
                muxReady.await(50, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun writeSample(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        if (info.size <= 0) return
        muxLock.withLock {
            if (!muxerStarted) return
            val slot = if (isVideo) 0 else 1
            var pts = info.presentationTimeUs - startUs
            if (pts < 0) return
            if (pts <= lastPtsUs[slot]) pts = lastPtsUs[slot] + 1
            lastPtsUs[slot] = pts
            val out = MediaCodec.BufferInfo().apply { set(info.offset, info.size, pts, info.flags) }
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, buf, out)
            samplesWritten++
        }
    }
}
