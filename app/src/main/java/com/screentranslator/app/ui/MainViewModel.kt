package com.screentranslator.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.screentranslator.app.BuildConfig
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
import com.screentranslator.app.update.AppUpdateManager
import com.screentranslator.app.update.OtaUpdateUiState
import com.screentranslator.app.update.ReleaseUpdateInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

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
    val appUpdateManager = AppUpdateManager(application.applicationContext)

    private val offlinePackState = MutableStateFlow(OfflinePackInternalState())

    private val _otaState = MutableStateFlow<OtaUpdateUiState>(OtaUpdateUiState.Idle)
    val otaState: StateFlow<OtaUpdateUiState> = _otaState.asStateFlow()

    private var checkUpdateJob: Job? = null
    private var downloadApkJob: Job? = null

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
        // Tự động kiểm tra bản cập nhật mới trên GitHub Releases ngay khi mở ứng dụng
        checkForUpdates(silent = true)

        viewModelScope.launch {
            ServiceStateHolder.modelDownloadedEvents.collectLatest {
                refreshDownloadedModels()
            }
        }
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (downloadApkJob?.isActive == true) return
        if (checkUpdateJob?.isActive == true) return

        checkUpdateJob = viewModelScope.launch {
            if (!silent) {
                _otaState.value = OtaUpdateUiState.Checking
            }

            val result = appUpdateManager.checkForLatestRelease()
            result
                .onSuccess { releaseInfo ->
                    if (releaseInfo != null) {
                        _otaState.value = OtaUpdateUiState.UpdateAvailable(releaseInfo)
                    } else if (!silent) {
                        _otaState.value = OtaUpdateUiState.UpToDate(
                            "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
                        )
                    } else if (_otaState.value is OtaUpdateUiState.Idle) {
                        _otaState.value = OtaUpdateUiState.UpToDate(
                            "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
                        )
                    }
                }
                .onFailure {
                    if (!silent) {
                        _otaState.value = OtaUpdateUiState.Error(
                            "Không thể kết nối GitHub để kiểm tra cập nhật. Hãy kiểm tra Internet."
                        )
                    }
                }
        }
    }

    fun startUpdateDownload(
        info: ReleaseUpdateInfo,
        onReadyToInstall: (File) -> Unit
    ) {
        if (downloadApkJob?.isActive == true) return

        downloadApkJob = viewModelScope.launch {
            _otaState.value = OtaUpdateUiState.Downloading(
                info = info,
                progressPercent = 0,
                downloadedMb = "0.0 MB",
                totalMb = info.apkSizeMbText
            )

            val result = appUpdateManager.downloadUpdateApk(info) { percent, downloadedBytes, totalBytes ->
                val dlMb = String.format("%.1f MB", downloadedBytes / (1024.0 * 1024.0))
                val totMb = if (totalBytes > 0) {
                    String.format("%.1f MB", totalBytes / (1024.0 * 1024.0))
                } else {
                    info.apkSizeMbText
                }
                _otaState.value = OtaUpdateUiState.Downloading(
                    info = info,
                    progressPercent = percent,
                    downloadedMb = dlMb,
                    totalMb = totMb
                )
            }

            result
                .onSuccess { apkFile ->
                    _otaState.value = OtaUpdateUiState.ReadyToInstall(info, apkFile)
                    onReadyToInstall(apkFile)
                }
                .onFailure { err ->
                    _otaState.value = OtaUpdateUiState.Error(
                        err.message ?: "Tải bản cập nhật thất bại, vui lòng thử lại."
                    )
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
