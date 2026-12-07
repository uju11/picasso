package com.drawingbuddy.core.image

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

@Immutable
data class NormalizedPoint(
    val x: Float,
    val y: Float,
)

@Immutable
data class ComputedHomography(
    val forwardRowMajor: FloatArray,
    val inverseRowMajor: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ComputedHomography) return false
        return forwardRowMajor.contentEquals(other.forwardRowMajor) &&
            inverseRowMajor.contentEquals(other.inverseRowMajor)
    }

    override fun hashCode(): Int {
        var result = forwardRowMajor.contentHashCode()
        result = 31 * result + inverseRowMajor.contentHashCode()
        return result
    }
}

/**
 * Computes OpenCV perspective homographies from 4 normalized frame corners and warps bitmaps
 * onto rectified surface coordinates.
 */
@Singleton
class HomographySolver @Inject constructor(
    private val overlayImageProcessor: OverlayImageProcessor,
) {
    fun isValidQuad(corners: List<NormalizedPoint>): Boolean {
        if (corners.size != 4) return false
        if (corners.any { !it.x.isFinite() || !it.y.isFinite() }) return false

        var areaSum = 0f
        var positiveCount = 0
        var negativeCount = 0

        for (i in 0 until 4) {
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]

            areaSum += a.x * b.y - b.x * a.y
            val abx = b.x - a.x
            val aby = b.y - a.y
            val bcx = c.x - b.x
            val bcy = c.y - b.y
            val cross = abx * bcy - aby * bcx
            if (abs(cross) < 1e-5f) return false
            if (cross > 0f) positiveCount++ else negativeCount++
        }

        val area = 0.5f * abs(areaSum)
        return area >= MIN_QUAD_AREA && (positiveCount == 4 || negativeCount == 4)
    }

    fun computeHomography(corners: List<NormalizedPoint>): ComputedHomography? {
        if (!isValidQuad(corners)) return null
        if (!overlayImageProcessor.ensureOpenCvInitialized()) return null

        val srcPoints = MatOfPoint2f(
            Point(corners[0].x.toDouble(), corners[0].y.toDouble()),
            Point(corners[1].x.toDouble(), corners[1].y.toDouble()),
            Point(corners[2].x.toDouble(), corners[2].y.toDouble()),
            Point(corners[3].x.toDouble(), corners[3].y.toDouble()),
        )
        val dstPoints = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(1.0, 0.0),
            Point(1.0, 1.0),
            Point(0.0, 1.0),
        )
        var hMat: Mat? = null
        var invMat: Mat? = null

        return try {
            hMat = Calib3d.findHomography(srcPoints, dstPoints)
            if (hMat.empty() || hMat.rows() != 3 || hMat.cols() != 3) return null

            invMat = Mat()
            val det = Core.invert(hMat, invMat)
            if (det == 0.0 || invMat.empty()) return null

            val forwardData = DoubleArray(9)
            val inverseData = DoubleArray(9)
            hMat.get(0, 0, forwardData)
            invMat.get(0, 0, inverseData)
            if (forwardData.any { !it.isFinite() } || inverseData.any { !it.isFinite() }) {
                return null
            }

            ComputedHomography(
                forwardRowMajor = FloatArray(9) { forwardData[it].toFloat() },
                inverseRowMajor = FloatArray(9) { inverseData[it].toFloat() },
            )
        } finally {
            srcPoints.release()
            dstPoints.release()
            hMat?.release()
            invMat?.release()
        }
    }

    suspend fun warpBitmap(
        source: Bitmap,
        corners: List<NormalizedPoint>,
        targetAspect: Float,
    ): Bitmap = withContext(Dispatchers.Default) {
        ensureActive()
        if (!isValidQuad(corners) || !overlayImageProcessor.ensureOpenCvInitialized()) {
            return@withContext source
        }

        val safeAspect = targetAspect.coerceIn(0.25f, 4f)
        val maxDim = max(source.width, source.height).coerceIn(480, 1280)
        val (outWidth, outHeight) = if (safeAspect >= 1f) {
            maxDim to (maxDim / safeAspect).roundToInt().coerceAtLeast(160)
        } else {
            (maxDim * safeAspect).roundToInt().coerceAtLeast(160) to maxDim
        }

        val srcW = source.width.toDouble()
        val srcH = source.height.toDouble()
        val srcPoints = MatOfPoint2f(
            Point(corners[0].x * srcW, corners[0].y * srcH),
            Point(corners[1].x * srcW, corners[1].y * srcH),
            Point(corners[2].x * srcW, corners[2].y * srcH),
            Point(corners[3].x * srcW, corners[3].y * srcH),
        )
        val dstPoints = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(outWidth.toDouble(), 0.0),
            Point(outWidth.toDouble(), outHeight.toDouble()),
            Point(0.0, outHeight.toDouble()),
        )

        val argbSource = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val srcMat = Mat()
        val dstMat = Mat()
        var hMat: Mat? = null

        return@withContext try {
            Utils.bitmapToMat(argbSource, srcMat)
            hMat = Calib3d.findHomography(srcPoints, dstPoints)
            if (hMat.empty() || hMat.rows() != 3 || hMat.cols() != 3) {
                return@withContext source
            }
            ensureActive()
            Imgproc.warpPerspective(
                srcMat,
                dstMat,
                hMat,
                Size(outWidth.toDouble(), outHeight.toDouble()),
                Imgproc.INTER_LINEAR,
                Core.BORDER_CONSTANT,
                Scalar(0.0, 0.0, 0.0, 255.0),
            )
            ensureActive()
            val outBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dstMat, outBitmap)
            outBitmap
        } finally {
            srcPoints.release()
            dstPoints.release()
            srcMat.release()
            dstMat.release()
            hMat?.release()
            if (argbSource !== source) {
                argbSource.recycle()
            }
        }
    }

    fun mapPoint(matrixRowMajor: FloatArray, x: Float, y: Float): NormalizedPoint? {
        if (matrixRowMajor.size != 9) return null
        val hw = matrixRowMajor[6] * x + matrixRowMajor[7] * y + matrixRowMajor[8]
        if (hw <= 1e-5f || !hw.isFinite()) return null
        val hx = (matrixRowMajor[0] * x + matrixRowMajor[1] * y + matrixRowMajor[2]) / hw
        val hy = (matrixRowMajor[3] * x + matrixRowMajor[4] * y + matrixRowMajor[5]) / hw
        if (!hx.isFinite() || !hy.isFinite()) return null
        return NormalizedPoint(hx, hy)
    }

    fun mapCalibratedRectToRawStream(
        visibleSurfaceRect: NormalizedRect,
        inverseHomographyRowMajor: FloatArray,
        paddingFraction: Float = 0.05f,
    ): NormalizedRect {
        var minU = Float.POSITIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        val steps = 4
        for (ix in 0..steps) {
            val u = visibleSurfaceRect.left + visibleSurfaceRect.width * (ix / steps.toFloat())
            for (iy in 0..steps) {
                val v = visibleSurfaceRect.top + visibleSurfaceRect.height * (iy / steps.toFloat())
                val mapped = mapPoint(inverseHomographyRowMajor, u, v) ?: continue
                minU = min(minU, mapped.x)
                minV = min(minV, mapped.y)
                maxU = max(maxU, mapped.x)
                maxV = max(maxV, mapped.y)
            }
        }
        if (!minU.isFinite() || !minV.isFinite() || maxU <= minU || maxV <= minV) {
            return NormalizedRect.FULL
        }
        val padU = (maxU - minU) * paddingFraction
        val padV = (maxV - minV) * paddingFraction
        val left = (minU - padU).coerceIn(0f, 0.96f)
        val top = (minV - padV).coerceIn(0f, 0.96f)
        val right = (maxU + padU).coerceIn((left + 0.04f).coerceAtMost(1f), 1f)
        val bottom = (maxV + padV).coerceIn((top + 0.04f).coerceAtMost(1f), 1f)
        return NormalizedRect(left = left, top = top, right = right, bottom = bottom)
    }

    suspend fun warpDetailCropToCalibratedPatch(
        cropBitmap: Bitmap,
        rawCropRect: NormalizedRect,
        visibleSurfaceRect: NormalizedRect,
        inverseHomographyRowMajor: FloatArray,
        targetSurfaceAspect: Float,
    ): Bitmap = withContext(Dispatchers.Default) {
        ensureActive()
        if (!overlayImageProcessor.ensureOpenCvInitialized() ||
            inverseHomographyRowMajor.size != 9 ||
            rawCropRect.width <= 1e-4f ||
            rawCropRect.height <= 1e-4f ||
            visibleSurfaceRect.width <= 1e-4f ||
            visibleSurfaceRect.height <= 1e-4f
        ) {
            return@withContext cropBitmap
        }

        val patchAspect = ((visibleSurfaceRect.width * targetSurfaceAspect.coerceIn(0.2f, 5f)) /
            visibleSurfaceRect.height).coerceIn(0.2f, 5f)
        val maxDim = max(cropBitmap.width, cropBitmap.height).coerceIn(320, 1440)
        val (outW, outH) = if (patchAspect >= 1f) {
            maxDim to (maxDim / patchAspect).roundToInt().coerceAtLeast(120)
        } else {
            (maxDim * patchAspect).roundToInt().coerceAtLeast(120) to maxDim
        }

        val surfCorners = arrayOf(
            NormalizedPoint(visibleSurfaceRect.left, visibleSurfaceRect.top),
            NormalizedPoint(visibleSurfaceRect.right, visibleSurfaceRect.top),
            NormalizedPoint(visibleSurfaceRect.right, visibleSurfaceRect.bottom),
            NormalizedPoint(visibleSurfaceRect.left, visibleSurfaceRect.bottom),
        )
        val cropPts = surfCorners.map { corner ->
            val rawPt = mapPoint(inverseHomographyRowMajor, corner.x, corner.y)
                ?: return@withContext cropBitmap
            val cx = ((rawPt.x - rawCropRect.left) / rawCropRect.width) * cropBitmap.width
            val cy = ((rawPt.y - rawCropRect.top) / rawCropRect.height) * cropBitmap.height
            Point(cx.toDouble(), cy.toDouble())
        }

        val srcMatPts = MatOfPoint2f(*cropPts.toTypedArray())
        val dstMatPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(outW.toDouble(), 0.0),
            Point(outW.toDouble(), outH.toDouble()),
            Point(0.0, outH.toDouble()),
        )

        val argbSource = if (cropBitmap.config == Bitmap.Config.ARGB_8888) {
            cropBitmap
        } else {
            cropBitmap.copy(Bitmap.Config.ARGB_8888, false)
        }

        val srcMat = Mat()
        val dstMat = Mat()
        var hMat: Mat? = null

        return@withContext try {
            Utils.bitmapToMat(argbSource, srcMat)
            hMat = Calib3d.findHomography(srcMatPts, dstMatPts)
            if (hMat.empty() || hMat.rows() != 3 || hMat.cols() != 3) {
                return@withContext cropBitmap
            }
            ensureActive()
            Imgproc.warpPerspective(
                srcMat,
                dstMat,
                hMat,
                Size(outW.toDouble(), outH.toDouble()),
                Imgproc.INTER_LINEAR,
                Core.BORDER_CONSTANT,
                Scalar(0.0, 0.0, 0.0, 0.0),
            )
            ensureActive()
            val outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dstMat, outBitmap)
            outBitmap
        } finally {
            srcMatPts.release()
            dstMatPts.release()
            srcMat.release()
            dstMat.release()
            hMat?.release()
            if (argbSource !== cropBitmap) {
                argbSource.recycle()
            }
        }
    }

    companion object {
        private const val MIN_QUAD_AREA = 0.005f

        val DEFAULT_CORNERS: List<NormalizedPoint> = listOf(
            NormalizedPoint(0.12f, 0.12f),
            NormalizedPoint(0.88f, 0.12f),
            NormalizedPoint(0.88f, 0.88f),
            NormalizedPoint(0.12f, 0.88f),
        )
    }
}
