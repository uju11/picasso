package com.drawingbuddy.core.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Applies color adjustments, posterization, invert, and OpenCV Canny line-art
 * to bounded overlay bitmaps on a background dispatcher.
 */
@Singleton
class OverlayImageProcessor @Inject constructor() {

    private val initLock = Any()

    @Volatile
    private var openCvInitialized = false

    fun ensureOpenCvInitialized(): Boolean {
        if (openCvInitialized) return true
        return synchronized(initLock) {
            if (!openCvInitialized) {
                openCvInitialized = runCatching { OpenCVLoader.initLocal() }.getOrDefault(false)
            }
            openCvInitialized
        }
    }

    suspend fun applyFilters(
        source: Bitmap,
        settings: OverlayFilterSettings,
    ): Bitmap = withContext(Dispatchers.Default) {
        ensureActive()
        if (settings.isIdentity) return@withContext source

        var working: Bitmap = source
        var ownsWorking = false

        try {
            val hasColorAdjust = settings.brightness != 0f ||
                settings.contrast != 1f ||
                settings.saturation != 1f ||
                settings.isGrayscale

            if (hasColorAdjust) {
                working = applyColorMatrix(
                    source = working,
                    brightness = settings.brightness,
                    contrast = settings.contrast,
                    saturation = if (settings.isGrayscale) 0f else settings.saturation,
                )
                ownsWorking = true
            }

            ensureActive()

            val needsOpenCvPass = settings.posterizeLevels != null ||
                settings.isLineArt ||
                settings.isInverted

            if (!needsOpenCvPass) {
                ownsWorking = false
                return@withContext working
            }

            if (ensureOpenCvInitialized()) {
                val processed = processWithOpenCv(working, settings)
                if (ownsWorking && working !== source) {
                    working.recycle()
                }
                ownsWorking = false
                return@withContext processed
            }

            // Fallback when native OpenCV fails to load: support invert via ColorMatrix.
            if (settings.isInverted) {
                val inverted = applyInvertMatrix(working)
                if (ownsWorking && working !== source) {
                    working.recycle()
                }
                ownsWorking = false
                return@withContext inverted
            }

            ownsWorking = false
            working
        } finally {
            if (ownsWorking && working !== source && !working.isRecycled) {
                working.recycle()
            }
        }
    }

    private fun applyColorMatrix(
        source: Bitmap,
        brightness: Float,
        contrast: Float,
        saturation: Float,
    ): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val matrix = ColorMatrix().apply { setSaturation(saturation) }

        val c = contrast
        val t = 128f * (1f - c) + brightness * 160f
        val bcMatrix = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        matrix.postConcat(bcMatrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        Canvas(out).drawBitmap(source, 0f, 0f, paint)
        return out
    }

    private fun applyInvertMatrix(source: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val matrix = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        Canvas(out).drawBitmap(source, 0f, 0f, paint)
        return out
    }

    private fun processWithOpenCv(
        source: Bitmap,
        settings: OverlayFilterSettings,
    ): Bitmap {
        val argbSource = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val rgbaMat = Mat()
        try {
            Utils.bitmapToMat(argbSource, rgbaMat)

            settings.posterizeLevels?.let { levels ->
                applyPosterizeLut(rgbaMat, levels.coerceIn(3, 8))
            }

            if (settings.isLineArt) {
                applyCannyLineArt(rgbaMat, settings.lineArtThreshold)
            }

            if (settings.isInverted) {
                applyInvertLut(rgbaMat)
            }

            val out = Bitmap.createBitmap(rgbaMat.cols(), rgbaMat.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgbaMat, out)
            return out
        } finally {
            rgbaMat.release()
            if (argbSource !== source && !argbSource.isRecycled) {
                argbSource.recycle()
            }
        }
    }

    private fun applyPosterizeLut(rgbaMat: Mat, levels: Int) {
        val lut = Mat(1, 256, CvType.CV_8UC4)
        val tmp = Mat()
        try {
            val data = ByteArray(256 * 4)
            for (i in 0 until 256) {
                val bucket = (i * levels) / 256
                val q = ((bucket * 255) / (levels - 1)).coerceIn(0, 255).toByte()
                val base = i * 4
                data[base] = q
                data[base + 1] = q
                data[base + 2] = q
                data[base + 3] = i.toByte()
            }
            lut.put(0, 0, data)
            Core.LUT(rgbaMat, lut, tmp)
            tmp.copyTo(rgbaMat)
        } finally {
            lut.release()
            tmp.release()
        }
    }

    private fun applyCannyLineArt(rgbaMat: Mat, threshold: Float) {
        val gray = Mat()
        val blurred = Mat()
        val edges = Mat()
        val zero = Mat.zeros(rgbaMat.size(), CvType.CV_8UC1)
        try {
            Imgproc.cvtColor(rgbaMat, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, blurred, Size(3.0, 3.0), 0.0)
            val high = threshold.toDouble().coerceIn(15.0, 240.0)
            val low = (high * 0.45).coerceAtLeast(5.0)
            Imgproc.Canny(blurred, edges, low, high)
            // Render crisp dark ink lines on a transparent background so the live canvas stays visible.
            Core.merge(listOf(zero, zero, zero, edges), rgbaMat)
        } finally {
            gray.release()
            blurred.release()
            edges.release()
            zero.release()
        }
    }

    private fun applyInvertLut(rgbaMat: Mat) {
        val lut = Mat(1, 256, CvType.CV_8UC4)
        val tmp = Mat()
        try {
            val data = ByteArray(256 * 4)
            for (i in 0 until 256) {
                val inv = (255 - i).toByte()
                val base = i * 4
                data[base] = inv
                data[base + 1] = inv
                data[base + 2] = inv
                data[base + 3] = i.toByte()
            }
            lut.put(0, 0, data)
            Core.LUT(rgbaMat, lut, tmp)
            tmp.copyTo(rgbaMat)
        } finally {
            lut.release()
            tmp.release()
        }
    }
}
