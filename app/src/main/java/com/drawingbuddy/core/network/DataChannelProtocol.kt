package com.drawingbuddy.core.network

import androidx.compose.runtime.Immutable
import com.drawingbuddy.core.image.NormalizedRect
import java.nio.ByteBuffer
import kotlin.math.min
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator

@OptIn(ExperimentalSerializationApi::class)
val ControlJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface DataChannelMessage {

    @Serializable
    @SerialName("setZoom")
    data class SetZoom(val zoomRatio: Float) : DataChannelMessage

    @Serializable
    @SerialName("setFocusLock")
    data class SetFocusLock(val locked: Boolean) : DataChannelMessage

    @Serializable
    @SerialName("setExposureLock")
    data class SetExposureLock(val locked: Boolean) : DataChannelMessage

    @Serializable
    @SerialName("setTorch")
    data class SetTorch(val enabled: Boolean) : DataChannelMessage

    @Serializable
    @SerialName("setResolution")
    data class SetResolution(val height: Int) : DataChannelMessage

    @Serializable
    @SerialName("setFps")
    data class SetFps(val fps: Int) : DataChannelMessage

    @Serializable
    @SerialName("requestDetail")
    data class RequestDetail(
        val requestId: Long,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val maxDim: Int = 1440,
    ) : DataChannelMessage

    @Serializable
    @SerialName("detailError")
    data class DetailError(
        val requestId: Long,
        val message: String,
    ) : DataChannelMessage

    @Immutable
    @Serializable
    @SerialName("eyeStatus")
    data class EyeCameraStatus(
        val zoomRatio: Float = 1f,
        val minZoomRatio: Float = 1f,
        val maxZoomRatio: Float = 4f,
        val isFocusLocked: Boolean = false,
        val isExposureLocked: Boolean = false,
        val hasFlashUnit: Boolean = false,
        val isTorchOn: Boolean = false,
        val resolutionHeight: Int = 720,
        val fps: Int = 30,
    ) : DataChannelMessage
}

data class DetailCropPacket(
    val requestId: Long,
    val rect: NormalizedRect,
    val jpegBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DetailCropPacket) return false
        return requestId == other.requestId &&
            rect == other.rect &&
            jpegBytes.contentEquals(other.jpegBytes)
    }

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + rect.hashCode()
        result = 31 * result + jpegBytes.contentHashCode()
        return result
    }
}

object DetailPacketCodec {
    private const val MAGIC = 0x44424352 // "DBCR"
    private const val HEADER_BYTES = 36
    private const val MAX_CHUNK_PAYLOAD_BYTES = 48 * 1024

    fun encodeChunks(
        requestId: Long,
        rect: NormalizedRect,
        jpegBytes: ByteArray,
    ): List<ByteArray> {
        if (jpegBytes.isEmpty()) return emptyList()
        val totalChunks = ((jpegBytes.size + MAX_CHUNK_PAYLOAD_BYTES - 1) / MAX_CHUNK_PAYLOAD_BYTES)
            .coerceAtLeast(1)
        return List(totalChunks) { chunkIdx ->
            val start = chunkIdx * MAX_CHUNK_PAYLOAD_BYTES
            val end = min(start + MAX_CHUNK_PAYLOAD_BYTES, jpegBytes.size)
            val payloadLen = end - start
            val buffer = ByteBuffer.allocate(HEADER_BYTES + payloadLen)
            buffer.putInt(MAGIC)
            buffer.putLong(requestId)
            buffer.putInt(chunkIdx)
            buffer.putInt(totalChunks)
            buffer.putFloat(rect.left)
            buffer.putFloat(rect.top)
            buffer.putFloat(rect.right)
            buffer.putFloat(rect.bottom)
            buffer.put(jpegBytes, start, payloadLen)
            buffer.array()
        }
    }

    class Assembler {
        private var currentRequestId: Long = -1L
        private var currentRect: NormalizedRect = NormalizedRect.FULL
        private var totalChunks: Int = 0
        private var chunks: Array<ByteArray?> = emptyArray()
        private var receivedCount: Int = 0

        @Synchronized
        fun pushChunk(packet: ByteArray): DetailCropPacket? {
            if (packet.size <= HEADER_BYTES) return null
            val buffer = ByteBuffer.wrap(packet)
            if (buffer.int != MAGIC) return null
            val requestId = buffer.long
            val chunkIdx = buffer.int
            val total = buffer.int
            val left = buffer.float
            val top = buffer.float
            val right = buffer.float
            val bottom = buffer.float

            if (total <= 0 || total > 512 || chunkIdx !in 0 until total) return null

            if (requestId < currentRequestId) {
                return null
            }
            if (requestId > currentRequestId || total != totalChunks) {
                currentRequestId = requestId
                currentRect = NormalizedRect(
                    left = left.coerceIn(0f, 1f),
                    top = top.coerceIn(0f, 1f),
                    right = right.coerceIn(0f, 1f),
                    bottom = bottom.coerceIn(0f, 1f),
                )
                totalChunks = total
                chunks = arrayOfNulls(total)
                receivedCount = 0
            }

            if (chunks[chunkIdx] == null) {
                val payload = ByteArray(buffer.remaining())
                buffer.get(payload)
                chunks[chunkIdx] = payload
                receivedCount += 1
            }

            if (receivedCount < totalChunks) return null

            val totalBytes = chunks.sumOf { it?.size ?: 0 }
            val assembled = ByteArray(totalBytes)
            var offset = 0
            for (part in chunks) {
                val data = part ?: return null
                System.arraycopy(data, 0, assembled, offset, data.size)
                offset += data.size
            }
            val result = DetailCropPacket(
                requestId = currentRequestId,
                rect = currentRect,
                jpegBytes = assembled,
            )
            reset()
            return result
        }

        @Synchronized
        fun reset() {
            currentRequestId = -1L
            currentRect = NormalizedRect.FULL
            totalChunks = 0
            chunks = emptyArray()
            receivedCount = 0
        }
    }
}
