package com.screentranslator.app.service

import android.os.Build
import com.screentranslator.app.model.AudioCaptureSource
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.model.LanguageOption
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.TranslationMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Trạng thái thời gian thực của Foreground Service, đồng bộ giữa:
 * - MainActivity (Jetpack Compose)
 * - ScreenTranslateService (Foreground Service)
 * - FloatingControlView, RoiSelectionView & OverlayCanvasView
 */
data class ServiceRuntimeState(
    val isServiceRunning: Boolean = false,
    val isTranslating: Boolean = false,
    val isComicBusy: Boolean = false,
    val hasComicOverlayVisible: Boolean = false,
    val isRoiLocked: Boolean = false,
    val isDownloadingModel: Boolean = false,
    val mode: TranslationMode = TranslationMode.SUBTITLE,
    val audioCaptureSource: AudioCaptureSource = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        AudioCaptureSource.INTERNAL_PLAYBACK
    } else {
        AudioCaptureSource.MICROPHONE
    },
    val sourceLanguage: LanguageOption = LanguageCatalog.defaultSource,
    val targetLanguage: LanguageOption = LanguageCatalog.defaultTarget,
    val recentPairs: List<LanguagePair> = LanguageCatalog.defaultRecentPairs,
    val statusMessage: String? = null
)

object ServiceStateHolder {
    private val _state = MutableStateFlow(ServiceRuntimeState())
    val state: StateFlow<ServiceRuntimeState> = _state.asStateFlow()

    // Sự kiện thông báo cho MainViewModel làm mới danh sách model đã tải khi Service tự động tải xong model
    private val _modelDownloadedEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val modelDownloadedEvents: SharedFlow<String> = _modelDownloadedEvents.asSharedFlow()

    fun notifyModelChanged(langCode: String) {
        _modelDownloadedEvents.tryEmit(langCode)
    }

    fun setServiceRunning(running: Boolean) {
        _state.update { current ->
            current.copy(
                isServiceRunning = running,
                isTranslating = if (!running) false else current.isTranslating,
                isComicBusy = if (!running) false else current.isComicBusy,
                hasComicOverlayVisible = if (!running) false else current.hasComicOverlayVisible,
                isRoiLocked = if (!running) false else current.isRoiLocked,
                statusMessage = if (!running) null else current.statusMessage
            )
        }
    }

    fun setTranslating(translating: Boolean) {
        _state.update { it.copy(isTranslating = translating) }
    }

    fun setComicBusy(busy: Boolean) {
        _state.update { it.copy(isComicBusy = busy) }
    }

    fun setComicOverlayVisible(visible: Boolean) {
        _state.update { it.copy(hasComicOverlayVisible = visible) }
    }

    fun setRoiLocked(locked: Boolean) {
        _state.update { it.copy(isRoiLocked = locked) }
    }

    fun setAudioCaptureSource(source: AudioCaptureSource) {
        _state.update { it.copy(audioCaptureSource = source) }
    }

    fun setDownloadingModel(downloading: Boolean, message: String? = null) {
        _state.update {
            it.copy(
                isDownloadingModel = downloading,
                statusMessage = message
            )
        }
    }

    fun updateConfig(
        mode: TranslationMode? = null,
        sourceLanguage: LanguageOption? = null,
        targetLanguage: LanguageOption? = null,
        recentPairs: List<LanguagePair>? = null
    ) {
        _state.update { current ->
            current.copy(
                mode = mode ?: current.mode,
                sourceLanguage = sourceLanguage ?: current.sourceLanguage,
                targetLanguage = targetLanguage ?: current.targetLanguage,
                recentPairs = recentPairs ?: current.recentPairs
            )
        }
    }

    fun setStatusMessage(message: String?) {
        _state.update { it.copy(statusMessage = message) }
    }
}
