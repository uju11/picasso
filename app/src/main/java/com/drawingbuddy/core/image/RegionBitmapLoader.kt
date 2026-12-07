package com.drawingbuddy.core.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
data class ImportedImageMeta(
    val filePath: String,
    val rawWidth: Int,
    val rawHeight: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val exifOrientation: Int,
)

@Immutable
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    companion object {
        val FULL = NormalizedRect(0f, 0f, 1f, 1f)
    }
}

@Immutable
data class RegionSlice(
    val bitmap: Bitmap,
    val normalizedRect: NormalizedRect,
)

/**
 * Loads large reference images using [BitmapRegionDecoder] with bounded `inSampleSize`
 * so the full high-resolution bitmap is never allocated in memory.
 */
@Singleton
class RegionBitmapLoader @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val overlayDir: File
        get() = File(context.filesDir, OVERLAY_DIR).apply { mkdirs() }

    suspend fun importFromUri(uri: Uri): ImportedImageMeta = withContext(Dispatchers.IO) {
        val dir = overlayDir
        val destFile = File(dir, "solo_${System.currentTimeMillis()}.img")
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: throw IOException("Unable to open selected image")

        // Remove older cached overlay files once the new file is safely on disk.
        dir.listFiles()?.forEach { file ->
            if (file != destFile) file.delete()
        }

        inspectMetaFromFile(destFile) ?: run {
            destFile.delete()
            throw IOException("Unsupported or empty image")
        }
    }

    suspend fun importFromLocalPath(localPath: String): ImportedImageMeta? = withContext(Dispatchers.IO) {
        val file = File(localPath)
        if (!file.exists()) return@withContext null
        inspectMetaFromFile(file)
    }

    private fun inspectMetaFromFile(file: File): ImportedImageMeta? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val swapsAxes = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val displayW = if (swapsAxes) bounds.outHeight else bounds.outWidth
        val displayH = if (swapsAxes) bounds.outWidth else bounds.outHeight

        return ImportedImageMeta(
            filePath = file.absolutePath,
            rawWidth = bounds.outWidth,
            rawHeight = bounds.outHeight,
            displayWidth = displayW,
            displayHeight = displayH,
            exifOrientation = orientation,
        )
    }

    suspend fun decodeRegion(
        meta: ImportedImageMeta,
        normalizedCrop: NormalizedRect = NormalizedRect.FULL,
        targetMaxPx: Int = DEFAULT_MAX_DECODE_PX,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val rawRect = mapDisplayRectToRaw(meta, normalizedCrop)
        if (rawRect.width() <= 0 || rawRect.height() <= 0) return@withContext null

        val sampleSize = computeSampleSize(
            width = rawRect.width(),
            height = rawRect.height(),
            targetMaxPx = targetMaxPx.coerceIn(512, DEFAULT_MAX_DECODE_PX),
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decoded = decodeWithRegionDecoder(meta.filePath, rawRect, options)
            ?: if (normalizedCrop == NormalizedRect.FULL) {
                BitmapFactory.decodeFile(meta.filePath, options)
            } else {
                null
            }
            ?: return@withContext null

        applyExifOrientation(decoded, meta.exifOrientation)
    }

    /**
     * Decodes only the normalized sub-region from an in-memory CameraX JPEG byte array via
     * [BitmapRegionDecoder], rotates/scales it to [targetMaxPx], and re-encodes as JPEG.
     */
    suspend fun cropJpegBytes(
        jpegBytes: ByteArray,
        sensorCropRect: Rect,
        fallbackRotationDegrees: Int,
        normalizedCrop: NormalizedRect,
        targetMaxPx: Int = 1440,
        jpegQuality: Int = 86,
    ): ByteArray? = withContext(Dispatchers.Default) {
        if (jpegBytes.isEmpty()) return@withContext null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@withContext null

        val exifOrientation = runCatching {
            ExifInterface(ByteArrayInputStream(jpegBytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_UNDEFINED)

        val effectiveOrientation = if (
            exifOrientation != ExifInterface.ORIENTATION_UNDEFINED &&
            exifOrientation != ExifInterface.ORIENTATION_NORMAL
        ) {
            exifOrientation
        } else {
            rotationDegreesToExifOrientation(fallbackRotationDegrees)
        }

        val activeRect = if (
            sensorCropRect.width() > 0 &&
            sensorCropRect.height() > 0 &&
            sensorCropRect.left >= 0 &&
            sensorCropRect.top >= 0 &&
            sensorCropRect.right <= rawW &&
            sensorCropRect.bottom <= rawH
        ) {
            sensorCropRect
        } else {
            Rect(0, 0, rawW, rawH)
        }

        val decodeRect = mapDisplayRectToSubRect(
            boundsRect = activeRect,
            exifOrientation = effectiveOrientation,
            crop = normalizedCrop,
        )
        if (decodeRect.width() <= 0 || decodeRect.height() <= 0) return@withContext null

        val boundedMax = targetMaxPx.coerceIn(512, DEFAULT_MAX_DECODE_PX)
        val sampleSize = computeSampleSize(
            width = decodeRect.width(),
            height = decodeRect.height(),
            targetMaxPx = boundedMax,
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val region = decodeWithByteArrayRegionDecoder(jpegBytes, decodeRect, options)
            ?: return@withContext null
        val oriented = applyExifOrientation(region, effectiveOrientation)

        val longest = max(oriented.width, oriented.height)
        val finalBitmap = if (longest > boundedMax) {
            val scale = boundedMax.toFloat() / longest.toFloat()
            val scaledW = (oriented.width * scale).roundToInt().coerceAtLeast(1)
            val scaledH = (oriented.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(oriented, scaledW, scaledH, true).also { scaled ->
                if (scaled !== oriented) oriented.recycle()
            }
        } else {
            oriented
        }

        return@withContext try {
            val out = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(60, 95), out)
            out.toByteArray()
        } finally {
            finalBitmap.recycle()
        }
    }

    private fun decodeWithByteArrayRegionDecoder(
        jpegBytes: ByteArray,
        rawRect: Rect,
        options: BitmapFactory.Options,
    ): Bitmap? {
        var decoder: BitmapRegionDecoder? = null
        return try {
            decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(jpegBytes, 0, jpegBytes.size)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(jpegBytes, 0, jpegBytes.size, false)
            }
            decoder.decodeRegion(rawRect, options)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            decoder?.recycle()
        }
    }

    private fun mapDisplayRectToSubRect(
        boundsRect: Rect,
        exifOrientation: Int,
        crop: NormalizedRect,
    ): Rect {
        val u0 = crop.left.coerceIn(0f, 1f)
        val v0 = crop.top.coerceIn(0f, 1f)
        val u1 = crop.right.coerceIn(0f, 1f)
        val v1 = crop.bottom.coerceIn(0f, 1f)
        if (u1 <= u0 || v1 <= v0) return Rect(0, 0, 0, 0)

        val p1 = displayToRawNormalized(u0, v0, exifOrientation)
        val p2 = displayToRawNormalized(u1, v1, exifOrientation)

        val bw = boundsRect.width()
        val bh = boundsRect.height()
        val left = (boundsRect.left + min(p1.first, p2.first) * bw).roundToInt()
            .coerceIn(boundsRect.left, boundsRect.right - 1)
        val top = (boundsRect.top + min(p1.second, p2.second) * bh).roundToInt()
            .coerceIn(boundsRect.top, boundsRect.bottom - 1)
        val right = (boundsRect.left + max(p1.first, p2.first) * bw).roundToInt()
            .coerceIn(left + 1, boundsRect.right)
        val bottom = (boundsRect.top + max(p1.second, p2.second) * bh).roundToInt()
            .coerceIn(top + 1, boundsRect.bottom)
        return Rect(left, top, right, bottom)
    }

    private fun rotationDegreesToExifOrientation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun decodeWithRegionDecoder(
        filePath: String,
        rawRect: Rect,
        options: BitmapFactory.Options,
    ): Bitmap? {
        var decoder: BitmapRegionDecoder? = null
        return try {
            decoder = openRegionDecoder(filePath)
            decoder?.decodeRegion(rawRect, options)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            decoder?.recycle()
        }
    }

    private fun openRegionDecoder(filePath: String): BitmapRegionDecoder? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ParcelFileDescriptor.open(File(filePath), ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                BitmapRegionDecoder.newInstance(pfd)
            }
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(filePath, false)
        }
    }

    private fun mapDisplayRectToRaw(
        meta: ImportedImageMeta,
        crop: NormalizedRect,
    ): Rect {
        val u0 = crop.left.coerceIn(0f, 1f)
        val v0 = crop.top.coerceIn(0f, 1f)
        val u1 = crop.right.coerceIn(0f, 1f)
        val v1 = crop.bottom.coerceIn(0f, 1f)
        if (u1 <= u0 || v1 <= v0) return Rect(0, 0, 0, 0)

        val p1 = displayToRawNormalized(u0, v0, meta.exifOrientation)
        val p2 = displayToRawNormalized(u1, v1, meta.exifOrientation)

        val left = (min(p1.first, p2.first) * meta.rawWidth).roundToInt().coerceIn(0, meta.rawWidth - 1)
        val top = (min(p1.second, p2.second) * meta.rawHeight).roundToInt().coerceIn(0, meta.rawHeight - 1)
        val right = (max(p1.first, p2.first) * meta.rawWidth).roundToInt().coerceIn(left + 1, meta.rawWidth)
        val bottom = (max(p1.second, p2.second) * meta.rawHeight).roundToInt().coerceIn(top + 1, meta.rawHeight)
        return Rect(left, top, right, bottom)
    }

    private fun displayToRawNormalized(u: Float, v: Float, orientation: Int): Pair<Float, Float> {
        return when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> (1f - u) to v
            ExifInterface.ORIENTATION_ROTATE_180 -> (1f - u) to (1f - v)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> u to (1f - v)
            ExifInterface.ORIENTATION_TRANSPOSE -> v to u
            ExifInterface.ORIENTATION_ROTATE_90 -> v to (1f - u)
            ExifInterface.ORIENTATION_TRANSVERSE -> (1f - v) to (1f - u)
            ExifInterface.ORIENTATION_ROTATE_270 -> (1f - v) to u
            else -> u to v
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }

        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) {
            bitmap.recycle()
        }
        return transformed
    }

    private fun computeSampleSize(width: Int, height: Int, targetMaxPx: Int): Int {
        var sample = 1
        while ((width / sample) > targetMaxPx || (height / sample) > targetMaxPx) {
            sample *= 2
        }
        return sample
    }

    companion object {
        private const val OVERLAY_DIR = "overlays"
        private const val DEFAULT_MAX_DECODE_PX = 2048
    }
}
