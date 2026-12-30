package com.screentranslator.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.screentranslator.app.data.TranslationPreferences
import com.screentranslator.app.data.UserTranslationConfig
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.model.LanguageOption
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.OfflineModelStatus
import com.screentranslator.app.model.TranslationMode
import com.screentranslator.app.service.ServiceRuntimeState
import com.screentranslator.app.service.ServiceStateHolder
import com.screentranslator.app.translation.OfflineModelManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val sourceLanguage: LanguageOption = LanguageCatalog.defaultSource,
    val targetLanguage: LanguageOption = LanguageCatalog.defaultTarget,
    val recentPairs: List<LanguagePair> = LanguageCatalog.defaultRecentPairs,
    val allLanguages: List<LanguageOption> = LanguageCatalog.allLanguages,
    val translationMode: TranslationMode = TranslationMode.SUBTITLE,
    val isServiceRunning: Boolean = false,
    val isTranslating: Boolean = false,
    val isDownloadingModel: Boolean = false,
    val statusMessage: String? = null,
    val downloadedModelCodes: Set<String> = emptySet(),
    val downloadingModelCodes: Set<String> = emptySet(),
    val modelFeedbackMessage: String? = null
) {
    fun getModelStatus(langCode: String): OfflineModelStatus {
        return when {
            downloadingModelCodes.contains(langCode) -> OfflineModelStatus.DOWNLOADING
            downloadedModelCodes.contains(langCode) -> OfflineModelStatus.DOWNLOADED
            else -> OfflineModelStatus.NOT_DOWNLOADED
        }
    }
}

private data class OfflinePackInternalState(
    val downloadedCodes: Set<String> = emptySet(),
    val downloadingCodes: Set<String> = emptySet(),
    val feedbackMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val preferences = TranslationPreferences(application.applicationContext)
    private val offlineModelManager = OfflineModelManager()

    private val offlinePackState = MutableStateFlow(OfflinePackInternalState())

    val uiState: StateFlow<MainUiState> = combine(
        preferences.configFlow,
        ServiceStateHolder.state,
        offlinePackState
    ) { config: UserTranslationConfig, runtime: ServiceRuntimeState, offline: OfflinePackInternalState ->
        MainUiState(
            sourceLanguage = config.sourceLanguage,
            targetLanguage = config.targetLanguage,
            recentPairs = config.recentPairs,
            allLanguages = LanguageCatalog.allLanguages,
            translationMode = config.translationMode,
            isServiceRunning = runtime.isServiceRunning,
            isTranslating = runtime.isTranslating,
            isDownloadingModel = runtime.isDownloadingModel,
            statusMessage = runtime.statusMessage,
            downloadedModelCodes = offline.downloadedCodes,
            downloadingModelCodes = offline.downloadingCodes,
            modelFeedbackMessage = offline.feedbackMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState()
    )

    init {
        refreshDownloadedModels()

        // Tự động cập nhật danh sách gói đã tải khi Service tải tự động trong lúc dịch
        viewModelScope.launch {
            ServiceStateHolder.modelDownloadedEvents.collectLatest {
                refreshDownloadedModels()
            }
        }
    }

    fun refreshDownloadedModels() {
        viewModelScope.launch {
            val codes = offlineModelManager.getDownloadedLanguageCodes()
            offlinePackState.update { it.copy(downloadedCodes = codes) }
        }
    }

    fun selectSourceLanguage(language: LanguageOption) {
        viewModelScope.launch {
            preferences.setSourceLanguage(language)
        }
    }

    fun selectTargetLanguage(language: LanguageOption) {
        viewModelScope.launch {
            preferences.setTargetLanguage(language)
        }
    }

    fun swapLanguages() {
        val current = uiState.value
        viewModelScope.launch {
            preferences.swapLanguages(
                currentSourceCode = current.sourceLanguage.code,
                currentTargetCode = current.targetLanguage.code
            )
        }
    }

    fun selectLanguagePair(pair: LanguagePair) {
        viewModelScope.launch {
            preferences.setLanguagePair(pair.sourceCode, pair.targetCode)
        }
    }

    fun selectTranslationMode(mode: TranslationMode) {
        viewModelScope.launch {
            preferences.setTranslationMode(mode)
            ServiceStateHolder.updateConfig(mode = mode)
        }
    }

    fun downloadOfflineModel(language: LanguageOption) {
        val code = language.code
        if (offlinePackState.value.downloadingCodes.contains(code)) return

        viewModelScope.launch {
            offlinePackState.update {
                it.copy(
                    downloadingCodes = it.downloadingCodes + code,
                    feedbackMessage = "Đang tải gói ${language.displayNameVi} (~30 MB)..."
                )
            }

            val result = offlineModelManager.downloadLanguageModel(code)
            val refreshed = offlineModelManager.getDownloadedLanguageCodes()

            offlinePackState.update {
                it.copy(
                    downloadedCodes = refreshed,
                    downloadingCodes = it.downloadingCodes - code,
                    feedbackMessage = if (result.isSuccess) {
                        "Đã tải xong gói ${language.displayNameVi}."
                    } else {
                        "Không thể tải gói ${language.displayNameVi}. Vui lòng kiểm tra mạng."
                    }
                )
            }
        }
    }

    fun deleteOfflineModel(language: LanguageOption) {
        val code = language.code
        if (offlinePackState.value.downloadingCodes.contains(code)) return

        viewModelScope.launch {
            val result = offlineModelManager.deleteLanguageModel(code)
            val refreshed = offlineModelManager.getDownloadedLanguageCodes()

            offlinePackState.update {
                it.copy(
                    downloadedCodes = refreshed,
                    feedbackMessage = if (result.isSuccess && !refreshed.contains(code)) {
                        "Đã xóa gói ${language.displayNameVi} khỏi bộ nhớ."
                    } else if (code == "en") {
                        "Gói Tiếng Anh là gói cầu nối mặc định của ML Kit nên hệ thống giữ lại."
                    } else {
                        "Không thể xóa gói ${language.displayNameVi}."
                    }
                )
            }
        }
    }
}
