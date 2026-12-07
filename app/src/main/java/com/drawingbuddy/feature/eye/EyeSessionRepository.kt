package com.drawingbuddy.feature.eye

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import com.drawingbuddy.core.network.PairingPayload
import com.drawingbuddy.core.network.StreamLinkState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.VideoTrack

@Immutable
data class EyeSessionState(
    val isServiceRunning: Boolean = false,
    val linkState: StreamLinkState = StreamLinkState.Searching,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val needsLocationPermission: Boolean = false,
    val pairingPayload: PairingPayload? = null,
    val qrBitmap: Bitmap? = null,
    val localVideoTrack: VideoTrack? = null,
)

@Singleton
class EyeSessionRepository @Inject constructor() {

    private val _state = MutableStateFlow(EyeSessionState())
    val state: StateFlow<EyeSessionState> = _state.asStateFlow()

    fun update(transform: (EyeSessionState) -> EyeSessionState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = EyeSessionState()
    }
}
