package com.drawingbuddy.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.drawingbuddy.R
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.overlay.OverlayTransform
import com.drawingbuddy.core.overlay.computeFittedBoxSize
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

@Composable
fun StreamStatusPill(
    linkState: StreamLinkState,
    latencyMs: Int? = null,
    showLatency: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val (labelRes, dotColor) = when (linkState) {
        StreamLinkState.Searching -> R.string.state_searching to Color(0xFF8AB4F8)
        StreamLinkState.Connecting -> R.string.state_connecting to Color(0xFFFFD54F)
        StreamLinkState.Live -> R.string.state_live to Color(0xFF69F0AE)
        StreamLinkState.Reconnecting -> R.string.state_reconnecting to Color(0xFFFF8A65)
    }

    Surface(
        color = Color(0xCC121418),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            if (showLatency) {
                val latencyColor = when {
                    latencyMs == null -> MaterialTheme.colorScheme.onSurfaceVariant
                    latencyMs < 60 -> Color(0xFF69F0AE)
                    latencyMs < 150 -> Color(0xFFFFD54F)
                    else -> Color(0xFFFF5252)
                }
                Spacer(modifier = Modifier.width(2.dp))
                Text(
                    text = if (latencyMs != null) {
                        stringResource(R.string.latency_ms, latencyMs)
                    } else {
                        stringResource(R.string.latency_unknown)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = latencyColor,
                )
            }
        }
    }
}

@Stable
class StreamSurfaceHandle {
    internal var textureView: TextureView? = null

    fun captureBitmap(): Bitmap? =
        textureView?.takeIf { it.isAvailable && it.width > 0 && it.height > 0 }?.bitmap
}

@Composable
fun WebRtcVideoSurface(
    videoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context,
    modifier: Modifier = Modifier,
    handle: StreamSurfaceHandle? = null,
    isFrozen: Boolean = false,
    collectThumbnails: Boolean = false,
    inverseHomographyRowMajor: FloatArray? = null,
    onFrameSizeChanged: ((Int, Int) -> Unit)? = null,
    onFreezeFrameCaptured: ((Bitmap) -> Unit)? = null,
    onThumbnailCaptured: ((Bitmap) -> Unit)? = null,
) {
    var viewRef by remember { mutableStateOf<WebRtcTextureView?>(null) }

    DisposableEffect(viewRef, videoTrack) {
        val view = viewRef
        if (view != null && videoTrack != null) {
            videoTrack.addSink(view)
        }
        onDispose {
            if (view != null && videoTrack != null) {
                runCatching { videoTrack.removeSink(view) }
            }
        }
    }

    DisposableEffect(handle, viewRef) {
        handle?.textureView = viewRef
        onDispose {
            if (handle?.textureView === viewRef) {
                handle?.textureView = null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (handle?.textureView === viewRef) {
                handle?.textureView = null
            }
            viewRef?.release()
            viewRef = null
        }
    }

    AndroidView(
        factory = { context ->
            WebRtcTextureView(context).apply {
                init(eglBaseContext)
                this.onFrameSizeChanged = onFrameSizeChanged
                this.onFreezeFrameCaptured = onFreezeFrameCaptured
                this.onThumbnailCaptured = onThumbnailCaptured
                updateHomography(inverseHomographyRowMajor)
                updatePlaybackState(isFrozen = isFrozen, collectThumbnails = collectThumbnails)
                viewRef = this
                handle?.textureView = this
            }
        },
        update = { view ->
            view.onFrameSizeChanged = onFrameSizeChanged
            view.onFreezeFrameCaptured = onFreezeFrameCaptured
            view.onThumbnailCaptured = onThumbnailCaptured
            view.updateHomography(inverseHomographyRowMajor)
            view.updatePlaybackState(isFrozen = isFrozen, collectThumbnails = collectThumbnails)
        },
        modifier = modifier,
    )
}

@Composable
fun StreamMinimap(
    thumbnail: Bitmap?,
    streamWidth: Int,
    streamHeight: Int,
    viewportSize: IntSize,
    streamTransform: OverlayTransform,
    onResetClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (streamWidth <= 0 || streamHeight <= 0 || viewportSize.width <= 0 || viewportSize.height <= 0) {
        return
    }
    val streamAspect = (streamWidth.toFloat() / streamHeight.toFloat()).coerceIn(0.4f, 2.5f)
    val thumbImage = remember(thumbnail) { thumbnail?.asImageBitmap() }
    val baseSize = computeFittedBoxSize(
        contentWidth = streamWidth,
        contentHeight = streamHeight,
        viewport = viewportSize,
        fillFraction = 1f,
    )

    Surface(
        color = Color(0xCC0E0F12),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .width(124.dp)
            .aspectRatio(streamAspect)
            .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(10.dp))
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onResetClick),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            thumbImage?.let { img ->
                drawImage(
                    image = img,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                )
            }

            if (baseSize.width > 0f && baseSize.height > 0f && streamTransform.scale > 0f) {
                val halfVw = viewportSize.width / 2f
                val halfVh = viewportSize.height / 2f
                val rad = Math.toRadians(-streamTransform.rotationDegrees.toDouble())
                val cosInv = cos(rad).toFloat()
                val sinInv = sin(rad).toFloat()
                val flipSign = if (streamTransform.isFlippedHorizontal) -1f else 1f

                fun mapCorner(screenX: Float, screenY: Float): Offset {
                    val sx = screenX - halfVw - streamTransform.offsetX
                    val sy = screenY - halfVh - streamTransform.offsetY
                    val rx = sx * cosInv - sy * sinInv
                    val ry = sx * sinInv + sy * cosInv
                    val localX = (rx / streamTransform.scale) * flipSign
                    val localY = ry / streamTransform.scale
                    val u = ((localX + baseSize.width / 2f) / baseSize.width).coerceIn(-0.2f, 1.2f)
                    val v = ((localY + baseSize.height / 2f) / baseSize.height).coerceIn(-0.2f, 1.2f)
                    return Offset(u * size.width, v * size.height)
                }

                val c0 = mapCorner(0f, 0f)
                val c1 = mapCorner(viewportSize.width.toFloat(), 0f)
                val c2 = mapCorner(viewportSize.width.toFloat(), viewportSize.height.toFloat())
                val c3 = mapCorner(0f, viewportSize.height.toFloat())

                val viewportPath = Path().apply {
                    moveTo(c0.x, c0.y)
                    lineTo(c1.x, c1.y)
                    lineTo(c2.x, c2.y)
                    lineTo(c3.x, c3.y)
                    close()
                }

                clipRect {
                    drawPath(path = viewportPath, color = Color(0x338AB4F8))
                    drawPath(
                        path = viewportPath,
                        color = Color(0xFF8AB4F8),
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                }
            }
        }
    }
}

private class WebRtcTextureView(context: Context) :
    TextureView(context),
    VideoSink,
    TextureView.SurfaceTextureListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val homographyDrawer = HomographyGlDrawer()
    private val eglRenderer = EglRenderer("DrawingBuddyTexture")
    private var isInitialized = false
    private var viewWidth = 0
    private var viewHeight = 0
    private var hasActiveHomography = false

    @Volatile private var isFrozenFlag = false
    @Volatile private var pendingFreezeCapture = false
    @Volatile private var collectThumbnailsFlag = false
    @Volatile private var lastWidth = 0
    @Volatile private var lastHeight = 0
    @Volatile private var lastThumbnailMs = 0L

    var onFrameSizeChanged: ((Int, Int) -> Unit)? = null
    var onFreezeFrameCaptured: ((Bitmap) -> Unit)? = null
    var onThumbnailCaptured: ((Bitmap) -> Unit)? = null

    fun init(eglBaseContext: EglBase.Context) {
        if (isInitialized) return
        isInitialized = true
        isOpaque = false
        eglRenderer.init(eglBaseContext, EglBase.CONFIG_PLAIN, homographyDrawer)
        surfaceTextureListener = this
    }

    fun updateHomography(inverseHomographyRowMajor: FloatArray?) {
        homographyDrawer.setInverseHomographyRowMajor(inverseHomographyRowMajor)
        val nextActive = inverseHomographyRowMajor != null
        if (nextActive != hasActiveHomography) {
            hasActiveHomography = nextActive
            applyLayoutAspectRatio()
        }
    }

    fun updatePlaybackState(isFrozen: Boolean, collectThumbnails: Boolean) {
        collectThumbnailsFlag = collectThumbnails
        if (isFrozen && !isFrozenFlag && !pendingFreezeCapture) {
            pendingFreezeCapture = true
            eglRenderer.addFrameListener(
                { bmp ->
                    mainHandler.post { onFreezeFrameCaptured?.invoke(bmp) }
                },
                1.0f,
            )
        } else if (!isFrozen) {
            pendingFreezeCapture = false
            isFrozenFlag = false
        }
    }

    override fun onFrame(frame: VideoFrame) {
        val w = frame.rotatedWidth
        val h = frame.rotatedHeight
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w
            lastHeight = h
            mainHandler.post { onFrameSizeChanged?.invoke(w, h) }
        }

        if (pendingFreezeCapture) {
            pendingFreezeCapture = false
            isFrozenFlag = true
            eglRenderer.onFrame(frame)
            return
        }

        if (isFrozenFlag) return

        eglRenderer.onFrame(frame)

        if (collectThumbnailsFlag) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastThumbnailMs >= THUMBNAIL_INTERVAL_MS) {
                lastThumbnailMs = now
                eglRenderer.addFrameListener(
                    { bmp ->
                        mainHandler.post { onThumbnailCaptured?.invoke(bmp) }
                    },
                    0.25f,
                )
            }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        eglRenderer.createEglSurface(surface)
        applyLayoutAspectRatio()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        applyLayoutAspectRatio()
    }

    private fun applyLayoutAspectRatio() {
        if (!isInitialized) return
        val ratio = if (hasActiveHomography || viewWidth <= 0 || viewHeight <= 0) {
            0f
        } else {
            viewWidth.toFloat() / viewHeight.coerceAtLeast(1)
        }
        eglRenderer.setLayoutAspectRatio(ratio)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val latch = CountDownLatch(1)
        eglRenderer.releaseEglSurface { latch.countDown() }
        runCatching { latch.await(400, TimeUnit.MILLISECONDS) }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    fun release() {
        runCatching { eglRenderer.clearImage() }
        runCatching { eglRenderer.release() }
    }

    companion object {
        private const val THUMBNAIL_INTERVAL_MS = 450L
    }
}
