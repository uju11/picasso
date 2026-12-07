package com.drawingbuddy.feature.eye

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import com.drawingbuddy.core.webrtc.WebRtcFactoryProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.EglBase

@HiltViewModel
class EyeViewModel @Inject constructor(
    private val repository: EyeSessionRepository,
    private val webRtcFactoryProvider: WebRtcFactoryProvider,
) : ViewModel() {

    val state: StateFlow<EyeSessionState> = repository.state
    val eglBaseContext: EglBase.Context get() = webRtcFactoryProvider.eglBaseContext

    fun startEye(context: Context) {
        if (state.value.isServiceRunning) return
        ContextCompat.startForegroundService(context, EyeStreamingService.startIntent(context))
    }

    fun stopEye(context: Context) {
        if (!state.value.isServiceRunning) {
            repository.reset()
            return
        }
        context.startService(EyeStreamingService.stopIntent(context))
    }
}
