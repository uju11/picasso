package com.drawingbuddy.core.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.view.Surface
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

@Immutable
data class TimeLapseState(
    val isRecording: Boolean = false,
    val frameCount: Int = 0,
    val elapsedMs: Long = 0L,
    val isSaving: Boolean = false,
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    companion object {
        const val DEFAULT_INTERVAL_MS = 1500L
    }
}

/**
 * Hardware H.264 MP4 time-lapse encoder backed by [MediaCodec] surface input and [MediaMuxer].
 * Rewrites presentation timestamps per captured frame so variable real-world capture intervals
 * play smoothly at constant 24 fps.
 */
@Singleton
class TimeLapseRecorder @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val gallerySaver: GallerySaver,
) {
    private val encoderDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private val _state = MutableStateFlow(TimeLapseState())
    val state: StateFlow<TimeLapseState> = _state.asStateFlow()

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var encodedFrameCount: Long = 0L
    private var capturedCount: Int = 0
    private var startedAtMs: Long = 0L
    private var videoWidth: Int = DEFAULT_WIDTH
    private var videoHeight: Int = DEFAULT_HEIGHT
    private var outputFile: File? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    suspend fun start(
        sampleWidth: Int,
        sampleHeight: Int,
        intervalMs: Long = TimeLapseState.DEFAULT_INTERVAL_MS,
    ): Boolean = withContext(encoderDispatcher) {
        releaseInternal(deleteFile = true)

        val (targetW, targetH) = computeVideoDimensions(sampleWidth, sampleHeight)
        val dir = File(context.cacheDir, "timelapse").apply { mkdirs() }
        val file = File(dir, "tl_${System.currentTimeMillis()}.mp4")

        val candidates = listOf(
            targetW to targetH,
            960 to 540,
            640 to 480,
        ).distinct()

        for ((w, h) in candidates) {
            if (tryStartEncoder(w, h, file)) {
                videoWidth = w
                videoHeight = h
                outputFile = file
                startedAtMs = System.currentTimeMillis()
                capturedCount = 0
                encodedFrameCount = 0L
                _state.value = TimeLapseState(
                    isRecording = true,
                    frameCount = 0,
                    elapsedMs = 0L,
                    isSaving = false,
                    intervalMs = intervalMs,
                )
                return@withContext true
            }
        }
        runCatching { file.delete() }
        false
    }

    suspend fun appendFrame(bitmap: Bitmap) = withContext(encoderDispatcher) {
        val surface = inputSurface ?: return@withContext
        val activeCodec = codec ?: return@withContext
        if (!_state.value.isRecording) return@withContext

        val canvas = runCatching { surface.lockCanvas(null) }.getOrNull() ?: return@withContext
        try {
            canvas.drawColor(Color.BLACK)
            val srcW = bitmap.width.coerceAtLeast(1).toFloat()
            val srcH = bitmap.height.coerceAtLeast(1).toFloat()
            val scale = min(videoWidth / srcW, videoHeight / srcH)
            val drawW = srcW * scale
            val drawH = srcH * scale
            val dx = (videoWidth - drawW) / 2f
            val dy = (videoHeight - drawH) / 2f
            val matrix = Matrix().apply {
                postScale(scale, scale)
                postTranslate(dx, dy)
            }
            canvas.drawBitmap(bitmap, matrix, paint)
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }

        drainEncoder(activeCodec, endOfStream = false)
        capturedCount += 1
        val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        _state.update {
            it.copy(
                frameCount = capturedCount,
                elapsedMs = elapsed,
            )
        }
    }

    suspend fun stopAndSave(): Uri? = withContext(encoderDispatcher) {
        val activeCodec = codec ?: run {
            releaseInternal(deleteFile = true)
            _state.value = TimeLapseState()
            return@withContext null
        }

        _state.update { it.copy(isRecording = false, isSaving = true) }

        val tempFile = outputFile
        var hadFrames = false
        try {
            runCatching { activeCodec.signalEndOfInputStream() }
            drainEncoder(activeCodec, endOfStream = true)
            hadFrames = muxerStarted && encodedFrameCount > 0L
        } finally {
            releaseEncoderOnly()
        }

        val savedUri = if (hadFrames && tempFile != null && tempFile.exists() && tempFile.length() > 0L) {
            gallerySaver.saveVideoToGallery(tempFile)
        } else {
            null
        }
        runCatching { tempFile?.delete() }
        outputFile = null
        _state.value = TimeLapseState()
        savedUri
    }

    suspend fun cancel() = withContext(encoderDispatcher) {
        releaseInternal(deleteFile = true)
        _state.value = TimeLapseState()
    }

    private fun tryStartEncoder(width: Int, height: Int, outFile: File): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE_BPS)
                setInteger(MediaFormat.KEY_FRAME_RATE, PLAYBACK_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            }
            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = mc.createInputSurface()
            mc.start()
            val mx = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec = mc
            inputSurface = surf
            muxer = mx
            trackIndex = -1
            muxerStarted = false
            true
        } catch (_: Exception) {
            releaseInternal(deleteFile = false)
            false
        }
    }

    private fun drainEncoder(activeCodec: MediaCodec, endOfStream: Boolean) {
        val bufferInfo = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var eosAttempts = 0

        while (true) {
            val outputIndex = try {
                activeCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            } catch (_: Exception) {
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++eosAttempts > 60) break
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val mx = muxer ?: break
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(activeCodec.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                }
                outputIndex >= 0 -> {
                    val encodedData = activeCodec.getOutputBuffer(outputIndex)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                    if (encodedData != null && !isConfig && bufferInfo.size > 0 && muxerStarted && trackIndex >= 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        bufferInfo.presentationTimeUs = encodedFrameCount * FRAME_DURATION_US
                        runCatching { muxer?.writeSampleData(trackIndex, encodedData, bufferInfo) }
                        encodedFrameCount += 1L
                    }

                    activeCodec.releaseOutputBuffer(outputIndex, false)
                    if (isEos) break
                }
            }
        }
    }

    private fun releaseEncoderOnly() {
        val mx = muxer
        val started = muxerStarted && encodedFrameCount > 0L
        muxer = null
        muxerStarted = false
        trackIndex = -1
        if (mx != null) {
            if (started) {
                runCatching { mx.stop() }
            }
            runCatching { mx.release() }
        }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    private fun releaseInternal(deleteFile: Boolean) {
        releaseEncoderOnly()
        if (deleteFile) {
            runCatching { outputFile?.delete() }
        }
        outputFile = null
        encodedFrameCount = 0L
        capturedCount = 0
    }

    private fun computeVideoDimensions(sampleWidth: Int, sampleHeight: Int): Pair<Int, Int> {
        val safeW = sampleWidth.coerceAtLeast(320)
        val safeH = sampleHeight.coerceAtLeast(320)
        val aspect = safeW.toFloat() / safeH.toFloat()
        val rawW: Int
        val rawH: Int
        if (aspect >= 1f) {
            rawW = DEFAULT_WIDTH
            rawH = (DEFAULT_WIDTH / aspect).roundToInt()
        } else {
            rawH = DEFAULT_WIDTH
            rawW = (DEFAULT_WIDTH * aspect).roundToInt()
        }
        return roundToMultipleOf16(rawW) to roundToMultipleOf16(rawH)
    }

    private fun roundToMultipleOf16(value: Int): Int =
        ((value + 8) / 16 * 16).coerceIn(320, 1280)

    companion object {
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720
        private const val BIT_RATE_BPS = 4_000_000
        private const val PLAYBACK_FPS = 24
        private const val I_FRAME_INTERVAL_SEC = 1
        private const val FRAME_DURATION_US = 1_000_000L / PLAYBACK_FPS
    }
}
