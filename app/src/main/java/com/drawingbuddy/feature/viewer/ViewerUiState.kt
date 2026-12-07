package com.drawingbuddy.feature.viewer

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import com.drawingbuddy.core.image.HomographySolver
import com.drawingbuddy.core.image.NormalizedPoint
import com.drawingbuddy.core.image.RegionSlice
import com.drawingbuddy.core.media.TimeLapseState
import com.drawingbuddy.core.network.DataChannelMessage.EyeCameraStatus
import com.drawingbuddy.core.network.PairingPayload
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.overlay.OverlayEngineState
import com.drawingbuddy.core.overlay.OverlayTransform
import org.webrtc.VideoTrack

enum class ViewerPanelTab {
    STREAM,
    REMOTE,
    OVERLAY,
    FILTERS,
    GRID,
}

enum class ViewerGestureTarget {
    STREAM,
    OVERLAY,
}

@Immutable
data class CalibrationUiState(
    val isEditing: Boolean = false,
    val isCalibrated: Boolean = false,
    val corners: List<NormalizedPoint> = HomographySolver.DEFAULT_CORNERS,
    val editCorners: List<NormalizedPoint> = HomographySolver.DEFAULT_CORNERS,
    val isEditQuadValid: Boolean = true,
    val inverseHomographyRowMajor: FloatArray? = null,
    val warpedFrozenBitmap: Bitmap? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CalibrationUiState) return false
        return isEditing == other.isEditing &&
            isCalibrated == other.isCalibrated &&
            corners == other.corners &&
            editCorners == other.editCorners &&
            isEditQuadValid == other.isEditQuadValid &&
            ((inverseHomographyRowMajor == null && other.inverseHomographyRowMajor == null) ||
                (inverseHomographyRowMajor != null &&
                    other.inverseHomographyRowMajor != null &&
                    inverseHomographyRowMajor.contentEquals(other.inverseHomographyRowMajor))) &&
            warpedFrozenBitmap == other.warpedFrozenBitmap
    }

    override fun hashCode(): Int {
        var result = isEditing.hashCode()
        result = 31 * result + isCalibrated.hashCode()
        result = 31 * result + corners.hashCode()
        result = 31 * result + editCorners.hashCode()
        result = 31 * result + isEditQuadValid.hashCode()
        result = 31 * result + (inverseHomographyRowMajor?.contentHashCode() ?: 0)
        result = 31 * result + (warpedFrozenBitmap?.hashCode() ?: 0)
        return result
    }
}

@Immutable
data class ViewerUiState(
    val hasCameraPermission: Boolean = false,
    val hasLocalNetworkPermission: Boolean = true,
    val needsLocalNetworkPermission: Boolean = false,
    val isScanning: Boolean = true,
    val linkState: StreamLinkState = StreamLinkState.Searching,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val latencyMs: Int? = null,
    val pairedPayload: PairingPayload? = null,
    val remoteVideoTrack: VideoTrack? = null,
    val streamWidth: Int = 1280,
    val streamHeight: Int = 720,
    val streamTransform: OverlayTransform = OverlayTransform(),
    val isFrozen: Boolean = false,
    val frozenBitmap: Bitmap? = null,
    val minimapThumbnail: Bitmap? = null,
    val isDataChannelOpen: Boolean = false,
    val eyeCameraStatus: EyeCameraStatus = EyeCameraStatus(),
    val isScreenLocked: Boolean = false,
    val activeTab: ViewerPanelTab = ViewerPanelTab.STREAM,
    val isPanelExpanded: Boolean = true,
    val gestureTarget: ViewerGestureTarget = ViewerGestureTarget.STREAM,
    val calibration: CalibrationUiState = CalibrationUiState(),
    val detailSlice: RegionSlice? = null,
    val isLoadingDetail: Boolean = false,
    val detailError: String? = null,
    val currentSessionId: Long? = null,
    val currentSessionName: String? = null,
    val timeLapse: TimeLapseState = TimeLapseState(),
    val isSavingSnapshot: Boolean = false,
    val statusMessage: String? = null,
    val overlay: OverlayEngineState = OverlayEngineState(),
)
