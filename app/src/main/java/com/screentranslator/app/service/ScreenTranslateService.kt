package com.screentranslator.app.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.screentranslator.app.R
import com.screentranslator.app.ScreenTranslatorApp
import com.screentranslator.app.audio.LiveAudioSpeechManager
import com.screentranslator.app.capture.ScreenCaptureManager
import com.screentranslator.app.data.TranslationPreferences
import com.screentranslator.app.model.AudioCaptureSource
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.TranslatedTextOverlay
import com.screentranslator.app.model.TranslationMode
import com.screentranslator.app.ocr.OcrProcessor
import com.screentranslator.app.ocr.TextSimilarity
import com.screentranslator.app.overlay.FloatingControlView
import com.screentranslator.app.overlay.OverlayCanvasView
import com.screentranslator.app.overlay.RoiSelectionView
import com.screentranslator.app.translation.MlKitTranslatorRepository
import com.screentranslator.app.translation.TranslatorRepository
import com.screentranslator.app.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground Service điều phối 3 chế độ dịch màn hình tốc độ cao:
 * 1. Video Mode (OCR): quét ~450ms/nhịp trong ROI, vẽ đè trực tiếp lên đúng tọa độ & cỡ phông chữ gốc.
 * 2. Audio Mode (Nghe phim): nghe giọng nói trong phim (Tiếng trong máy Android 13+ hoặc Micro) ->
 *    nhận diện streaming từng cụm từ -> dịch ML Kit on-device ~15ms -> hiện phụ đề phim thời gian thực.
 * 3. Comic Mode (Truyện tranh): downscale OCR + dịch song song tất cả bóng thoại cùng lúc.
 */
class ScreenTranslateService :
    LifecycleService(),
    FloatingControlView.Callbacks,
    LiveAudioSpeechManager.Callbacks {

    private lateinit var preferences: TranslationPreferences
    private lateinit var windowManager: WindowManager

    private var screenCaptureManager: ScreenCaptureManager? = null
    private var ocrProcessor: OcrProcessor? = null
    private var translatorRepository: TranslatorRepository? = null
    private var audioSpeechManager: LiveAudioSpeechManager? = null

    private var overlayCanvasView: OverlayCanvasView? = null
    private var roiSelectionView: RoiSelectionView? = null
    private var floatingControlView: FloatingControlView? = null

    private var videoPollingJob: Job? = null
    private var comicTranslateJob: Job? = null
    private var audioTranslateJob: Job? = null
    private var transientBannerJob: Job? = null
    private var warmUpJob: Job? = null

    private var lastRecognizedSubtitle: String = ""
    private var lastSubtitlePairKey: String = ""
    private var consecutiveEmptyRoiFrames: Int = 0
    private var isAudioEngineRunning: Boolean = false

    override fun onCreate() {
        super.onCreate()
        preferences = TranslationPreferences(applicationContext)
        windowManager = getSystemService(WindowManager::class.java)

        lifecycleScope.launch {
            preferences.configFlow.collectLatest { config ->
                val prevPair = "${ServiceStateHolder.state.value.sourceLanguage.code}->${ServiceStateHolder.state.value.targetLanguage.code}"
                val nextPair = "${config.sourceLanguage.code}->${config.targetLanguage.code}"
                if (prevPair != nextPair) {
                    lastRecognizedSubtitle = ""
                    lastSubtitlePairKey = ""
                    if (ServiceStateHolder.state.value.isServiceRunning) {
                        scheduleEngineWarmUp(
                            sourceLangCode = config.sourceLanguage.code,
                            targetLangCode = config.targetLanguage.code
                        )
                    }
                }

                ServiceStateHolder.updateConfig(
                    mode = config.translationMode,
                    sourceLanguage = config.sourceLanguage,
                    targetLanguage = config.targetLanguage,
                    recentPairs = config.recentPairs
                )
            }
        }

        lifecycleScope.launch {
            ServiceStateHolder.state.collectLatest { state ->
                syncUiWithRuntimeState(state)
            }
        }

        lifecycleScope.launch {
            ServiceStateHolder.modelDownloadedEvents.collectLatest { langCode ->
                translatorRepository?.invalidateVerifiedModel(langCode)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            ACTION_START -> handleStartAction(intent)
            ACTION_STOP -> stopServiceCleanly()
            ACTION_TOGGLE_TRANSLATION -> onToggleVideoTranslation()
            ACTION_SWITCH_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_MODE)
                val newMode = modeName?.let {
                    runCatching { TranslationMode.valueOf(it) }.getOrNull()
                } ?: toggleMode(ServiceStateHolder.state.value.mode)
                onSwitchMode(newMode)
            }
            ACTION_UPDATE_LANGUAGE -> {
                val srcCode = intent.getStringExtra(EXTRA_SOURCE_LANG)
                val dstCode = intent.getStringExtra(EXTRA_TARGET_LANG)
                lifecycleScope.launch {
                    if (srcCode != null && dstCode != null) {
                        preferences.setLanguagePair(srcCode, dstCode)
                    } else if (srcCode != null) {
                        preferences.setSourceLanguage(LanguageCatalog.fromCode(srcCode))
                    } else if (dstCode != null) {
                        preferences.setTargetLanguage(LanguageCatalog.fromCode(dstCode))
                    }
                }
            }
            null -> stopServiceCleanly()
        }

        return START_NOT_STICKY
    }

    private fun handleStartAction(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(
            intent,
            EXTRA_RESULT_DATA,
            Intent::class.java
        )

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.e(TAG, "Thiếu token MediaProjection hợp lệ. Dừng Service.")
            stopServiceCleanly()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "Chưa cấp quyền SYSTEM_ALERT_WINDOW. Dừng Service.")
            stopServiceCleanly()
            return
        }

        try {
            promoteToForeground()
        } catch (se: SecurityException) {
            Log.e(TAG, "Không thể đưa Service lên Foreground mediaProjection", se)
            stopServiceCleanly()
            return
        }

        releaseSessionResources()

        val capture = ScreenCaptureManager(
            context = applicationContext,
            onProjectionStopped = {
                lifecycleScope.launch { stopServiceCleanly() }
            }
        )

        if (!capture.start(resultCode, resultData)) {
            Log.e(TAG, "Khởi tạo ScreenCaptureManager thất bại.")
            stopServiceCleanly()
            return
        }

        screenCaptureManager = capture
        ocrProcessor = OcrProcessor()
        translatorRepository = MlKitTranslatorRepository()
        audioSpeechManager = LiveAudioSpeechManager(applicationContext, this)

        attachOverlaysToWindowManager()

        val currentState = ServiceStateHolder.state.value
        ServiceStateHolder.setServiceRunning(true)
        // Bật sẵn cho Video Mode và Audio Mode (Nghe phim)
        ServiceStateHolder.setTranslating(
            currentState.mode == TranslationMode.SUBTITLE ||
                currentState.mode == TranslationMode.AUDIO
        )

        scheduleEngineWarmUp(
            sourceLangCode = currentState.sourceLanguage.code,
            targetLangCode = currentState.targetLanguage.code
        )
    }

    private fun scheduleEngineWarmUp(sourceLangCode: String, targetLangCode: String) {
        warmUpJob?.cancel()
        warmUpJob = lifecycleScope.launch {
            val script = LanguageCatalog.resolveOcrScript(sourceLangCode)
            launch { ocrProcessor?.warmUp(script) }
            launch {
                translatorRepository?.warmUp(
                    sourceLangCode = sourceLangCode,
                    targetLangCode = targetLangCode,
                    onDownloadStateChanged = { downloading, msg ->
                        ServiceStateHolder.setDownloadingModel(downloading, msg)
                    }
                )
            }
        }
    }

    private fun attachOverlaysToWindowManager() {
        val canvasView = OverlayCanvasView(this)
        windowManager.addView(canvasView, OverlayCanvasView.createWindowLayoutParams())
        overlayCanvasView = canvasView

        val roiParams = RoiSelectionView.createInitialLayoutParams(this, windowManager)
        val roiView = RoiSelectionView(
            context = this,
            windowManager = windowManager,
            onRoiChanged = { _ -> }
        ).apply {
            bindLayoutParams(roiParams)
        }
        windowManager.addView(roiView, roiParams)
        roiSelectionView = roiView

        val floatingParams = FloatingControlView.createInitialLayoutParams(this)
        val controlView = FloatingControlView(
            context = this,
            windowManager = windowManager,
            callbacks = this
        ).apply {
            bindLayoutParams(floatingParams)
        }
        windowManager.addView(controlView, floatingParams)
        floatingControlView = controlView
    }

    private fun syncUiWithRuntimeState(state: ServiceRuntimeState) {
        if (!state.isServiceRunning) return

        floatingControlView?.renderState(state)
        overlayCanvasView?.setMode(state.mode)

        if (state.isDownloadingModel && !state.statusMessage.isNullOrBlank()) {
            overlayCanvasView?.setStatusBanner(state.statusMessage)
        } else if (!state.isComicBusy && state.statusMessage == null) {
            overlayCanvasView?.setStatusBanner(null)
        }

        val isVideoMode = state.mode == TranslationMode.SUBTITLE
        val isAudioMode = state.mode == TranslationMode.AUDIO

        roiSelectionView?.apply {
            visibility = if (isVideoMode) View.VISIBLE else View.GONE
            setLocked(state.isRoiLocked)
        }

        // Quản lý vòng lặp Video OCR Mode
        if (isVideoMode && state.isTranslating) {
            ensureVideoPollingLoopRunning()
        } else {
            stopVideoPollingLoop()
            if (isVideoMode && !state.isTranslating) {
                overlayCanvasView?.updateSubtitleOverlay(null)
            }
        }

        // Quản lý luồng Nghe phim (Live Audio Mode)
        if (isAudioMode && state.isTranslating) {
            val manager = audioSpeechManager
            if (manager != null) {
                if (!isAudioEngineRunning) {
                    isAudioEngineRunning = true
                    manager.start(
                        sourceLangCode = state.sourceLanguage.code,
                        captureSource = state.audioCaptureSource,
                        mediaProjection = screenCaptureManager?.getMediaProjection()
                    )
                } else {
                    manager.updateConfig(
                        sourceLangCode = state.sourceLanguage.code,
                        captureSource = state.audioCaptureSource,
                        mediaProjection = screenCaptureManager?.getMediaProjection()
                    )
                }
            }
        } else {
            if (isAudioEngineRunning) {
                isAudioEngineRunning = false
                audioSpeechManager?.stop()
                audioTranslateJob?.cancel()
            }
            if (isAudioMode && !state.isTranslating) {
                overlayCanvasView?.updateAudioSubtitle(null)
            }
        }

        refreshForegroundNotification()
    }

    // ================= LiveAudioSpeechManager.Callbacks (Chế độ Nghe phim) =================

    override fun onTranscriptUpdated(text: String, isFinal: Boolean) {
        val state = ServiceStateHolder.state.value
        if (!state.isServiceRunning || state.mode != TranslationMode.AUDIO || !state.isTranslating) {
            return
        }

        audioTranslateJob?.cancel()
        audioTranslateJob = lifecycleScope.launch {
            // Partial kết quả đang nói -> debounce siêu ngắn 150ms; Final kết thúc câu -> dịch ngay 0ms
            if (!isFinal) {
                delay(AUDIO_PARTIAL_DEBOUNCE_MS)
            }

            val latestState = ServiceStateHolder.state.value
            val translator = translatorRepository ?: return@launch

            val result = translator.translate(
                text = text,
                sourceLangCode = latestState.sourceLanguage.code,
                targetLangCode = latestState.targetLanguage.code,
                onDownloadStateChanged = { downloading, msg ->
                    ServiceStateHolder.setDownloadingModel(downloading, msg)
                }
            )

            result.onSuccess { translated ->
                if (ServiceStateHolder.state.value.mode == TranslationMode.AUDIO &&
                    ServiceStateHolder.state.value.isTranslating
                ) {
                    overlayCanvasView?.updateAudioSubtitle(translated)
                }
            }
        }
    }

    override fun onStatusChanged(message: String?) {
        if (!ServiceStateHolder.state.value.isDownloadingModel) {
            overlayCanvasView?.setStatusBanner(message)
        }
    }

    override fun onFallbackToMicrophone(reason: String) {
        ServiceStateHolder.setAudioCaptureSource(AudioCaptureSource.MICROPHONE)
        showTemporaryBanner(reason, durationMs = 2800L)
    }

    override fun onFatalError(message: String) {
        isAudioEngineRunning = false
        ServiceStateHolder.setTranslating(false)
        showTemporaryBanner(message, durationMs = 3600L)
    }

    // ================= Video Mode (OCR) =================

    private fun ensureVideoPollingLoopRunning() {
        if (videoPollingJob?.isActive == true) return

        lastRecognizedSubtitle = ""
        consecutiveEmptyRoiFrames = 0

        videoPollingJob = lifecycleScope.launch {
            while (isActive) {
                val state = ServiceStateHolder.state.value
                if (!state.isServiceRunning ||
                    state.mode != TranslationMode.SUBTITLE ||
                    !state.isTranslating
                ) {
                    break
                }

                processSingleVideoSubtitleTick(state)
                delay(VIDEO_SCAN_INTERVAL_MS)
            }
        }
    }

    private fun stopVideoPollingLoop() {
        videoPollingJob?.cancel()
        videoPollingJob = null
    }

    private suspend fun processSingleVideoSubtitleTick(state: ServiceRuntimeState) {
        val capture = screenCaptureManager ?: return
        val ocr = ocrProcessor ?: return
        val translator = translatorRepository ?: return
        val roiView = roiSelectionView ?: return
        val canvasView = overlayCanvasView ?: return

        if (roiView.visibility != View.VISIBLE || roiView.width <= 16 || roiView.height <= 16) {
            return
        }

        val cropScreenRect = roiView.getInnerCropScreenRect()

        val needTempHide = canvasView.hasActiveSubtitle() && canvasView.visibility == View.VISIBLE
        if (needTempHide) {
            canvasView.visibility = View.INVISIBLE
            delay(34)
        }

        val roiBitmap = try {
            capture.captureRoiBitmap(
                roiRect = cropScreenRect,
                isScreenCoordinates = true
            )
        } finally {
            if (needTempHide) {
                canvasView.visibility = View.VISIBLE
            }
        } ?: return

        val ocrResult = try {
            ocr.recognizeSubtitleWithBounds(roiBitmap, state.sourceLanguage.ocrScript)
        } finally {
            if (!roiBitmap.isRecycled) {
                roiBitmap.recycle()
            }
        }

        if (ocrResult == null || ocrResult.text.isBlank()) {
            consecutiveEmptyRoiFrames++
            if (consecutiveEmptyRoiFrames >= 2) {
                lastRecognizedSubtitle = ""
                canvasView.updateSubtitleOverlay(null)
            }
            return
        }

        consecutiveEmptyRoiFrames = 0
        val recognizedText = ocrResult.text
        val currentPairKey = "${state.sourceLanguage.code}->${state.targetLanguage.code}"

        if (currentPairKey == lastSubtitlePairKey &&
            TextSimilarity.isSimilarAboveThreshold(
                previous = lastRecognizedSubtitle,
                current = recognizedText,
                threshold = SUBTITLE_SIMILARITY_THRESHOLD
            )
        ) {
            return
        }

        lastRecognizedSubtitle = recognizedText
        lastSubtitlePairKey = currentPairKey

        val screenBoundingBox = Rect(
            cropScreenRect.left + ocrResult.localBoundingBox.left,
            cropScreenRect.top + ocrResult.localBoundingBox.top,
            cropScreenRect.left + ocrResult.localBoundingBox.right,
            cropScreenRect.top + ocrResult.localBoundingBox.bottom
        )

        val translationResult = translator.translate(
            text = recognizedText,
            sourceLangCode = state.sourceLanguage.code,
            targetLangCode = state.targetLanguage.code,
            onDownloadStateChanged = { downloading, msg ->
                ServiceStateHolder.setDownloadingModel(downloading, msg)
            }
        )

        translationResult
            .onSuccess { translated ->
                if (ServiceStateHolder.state.value.mode == TranslationMode.SUBTITLE &&
                    ServiceStateHolder.state.value.isTranslating
                ) {
                    canvasView.updateSubtitleOverlay(
                        TranslatedTextOverlay(
                            originalText = recognizedText,
                            translatedText = translated,
                            boundingBox = screenBoundingBox,
                            backgroundColor = Color.argb(232, 10, 14, 23),
                            textColor = Color.WHITE,
                            sourceTextSizePx = ocrResult.sourceTextSizePx
                        )
                    )
                }
            }
            .onFailure {
                showTemporaryBanner("Chưa thể tải gói ngôn ngữ. Hãy kiểm tra kết nối mạng.")
            }
    }

    // ================= Comic Mode =================

    private fun triggerComicPageTranslation() {
        if (comicTranslateJob?.isActive == true) return

        comicTranslateJob = lifecycleScope.launch {
            val capture = screenCaptureManager ?: return@launch
            val ocr = ocrProcessor ?: return@launch
            val translator = translatorRepository ?: return@launch
            val state = ServiceStateHolder.state.value

            ServiceStateHolder.setComicBusy(true)
            ServiceStateHolder.setComicOverlayVisible(false)

            try {
                overlayCanvasView?.clearAllOverlays()
                overlayCanvasView?.setStatusBanner(null)
                floatingControlView?.visibility = View.INVISIBLE

                delay(45)

                val fullBitmap = capture.captureFullScreenBitmap()

                floatingControlView?.visibility = View.VISIBLE

                if (fullBitmap == null) {
                    showTemporaryBanner("Không chụp được khung hình, vui lòng bấm thử lại.")
                    return@launch
                }

                overlayCanvasView?.setStatusBanner("⚡ Đang dịch nhanh trang truyện...")

                val systemInsets = capture.querySystemBarInsets()
                val clusters = try {
                    ocr.recognizeAndGroupComicPage(
                        fullScreenBitmap = fullBitmap,
                        script = state.sourceLanguage.ocrScript,
                        topSystemInsetPx = systemInsets.top,
                        bottomSystemInsetPx = systemInsets.bottom
                    )
                } finally {
                    if (!fullBitmap.isRecycled) {
                        fullBitmap.recycle()
                    }
                }

                if (clusters.isEmpty()) {
                    overlayCanvasView?.setStatusBanner(null)
                    showTemporaryBanner("Không tìm thấy văn bản (${state.sourceLanguage.displayNameVi}) trên trang này.")
                    return@launch
                }

                val sourceTexts = clusters.map { it.combinedText }
                val progressiveOverlays = arrayOfNulls<TranslatedTextOverlay>(clusters.size)
                val overlayUpdateLock = Any()

                val progressiveResult = translator.translateProgressive(
                    texts = sourceTexts,
                    sourceLangCode = state.sourceLanguage.code,
                    targetLangCode = state.targetLanguage.code,
                    onDownloadStateChanged = { downloading, msg ->
                        ServiceStateHolder.setDownloadingModel(downloading, msg)
                    },
                    onItemTranslated = { idx, translated ->
                        val viText = translated.trim()
                        if (viText.isNotEmpty() && ServiceStateHolder.state.value.mode == TranslationMode.COMIC) {
                            val cluster = clusters[idx]
                            val snapshot = synchronized(overlayUpdateLock) {
                                progressiveOverlays[idx] = TranslatedTextOverlay(
                                    originalText = cluster.combinedText,
                                    translatedText = viText,
                                    boundingBox = cluster.boundingBox,
                                    backgroundColor = cluster.backgroundColor,
                                    textColor = cluster.textColor,
                                    sourceTextSizePx = cluster.sourceTextSizePx,
                                    isParagraphLeftAligned = cluster.isParagraphLeftAligned
                                )
                                progressiveOverlays.filterNotNull()
                            }
                            overlayCanvasView?.setStatusBanner(null)
                            overlayCanvasView?.showComicOverlays(snapshot)
                            ServiceStateHolder.setComicOverlayVisible(snapshot.isNotEmpty())
                        }
                    }
                )

                overlayCanvasView?.setStatusBanner(null)

                progressiveResult.onFailure {
                    showTemporaryBanner("Tải gói dịch thất bại. Vui lòng kiểm tra kết nối Internet.")
                }
            } finally {
                floatingControlView?.visibility = View.VISIBLE
                ServiceStateHolder.setComicBusy(false)
            }
        }
    }

    private fun showTemporaryBanner(message: String, durationMs: Long = 2200L) {
        transientBannerJob?.cancel()
        transientBannerJob = lifecycleScope.launch {
            ServiceStateHolder.setStatusMessage(message)
            overlayCanvasView?.setStatusBanner(message)
            delay(durationMs)
            if (!ServiceStateHolder.state.value.isDownloadingModel) {
                ServiceStateHolder.setStatusMessage(null)
                overlayCanvasView?.setStatusBanner(null)
            }
        }
    }

    // ================= FloatingControlView.Callbacks =================

    override fun onToggleVideoTranslation() {
        val next = !ServiceStateHolder.state.value.isTranslating
        ServiceStateHolder.setTranslating(next)
        if (!next) {
            overlayCanvasView?.updateSubtitleOverlay(null)
            overlayCanvasView?.updateAudioSubtitle(null)
        }
    }

    override fun onToggleRoiLock() {
        val nextLock = !ServiceStateHolder.state.value.isRoiLocked
        ServiceStateHolder.setRoiLocked(nextLock)
    }

    override fun onToggleAudioSource() {
        val current = ServiceStateHolder.state.value.audioCaptureSource
        val next = if (current == AudioCaptureSource.INTERNAL_PLAYBACK) {
            AudioCaptureSource.MICROPHONE
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AudioCaptureSource.INTERNAL_PLAYBACK
            } else {
                showTemporaryBanner("Thu tiếng trong máy cần Android 13+. Đang dùng Micro.")
                AudioCaptureSource.MICROPHONE
            }
        }
        ServiceStateHolder.setAudioCaptureSource(next)
    }

    override fun onTranslateComicPage() {
        triggerComicPageTranslation()
    }

    override fun onClearComicOverlay() {
        overlayCanvasView?.clearAllOverlays()
        ServiceStateHolder.setComicOverlayVisible(false)
    }

    override fun onSwitchMode(mode: TranslationMode) {
        if (ServiceStateHolder.state.value.mode == mode) return
        stopVideoPollingLoop()
        comicTranslateJob?.cancel()
        audioTranslateJob?.cancel()
        if (isAudioEngineRunning) {
            isAudioEngineRunning = false
            audioSpeechManager?.stop()
        }
        ServiceStateHolder.setComicBusy(false)
        ServiceStateHolder.setComicOverlayVisible(false)
        overlayCanvasView?.clearAllOverlays()

        ServiceStateHolder.setTranslating(
            mode == TranslationMode.SUBTITLE || mode == TranslationMode.AUDIO
        )

        lifecycleScope.launch {
            preferences.setTranslationMode(mode)
        }
    }

    override fun onSwapLanguages() {
        val state = ServiceStateHolder.state.value
        lastRecognizedSubtitle = ""
        overlayCanvasView?.clearAllOverlays()
        ServiceStateHolder.setComicOverlayVisible(false)

        lifecycleScope.launch {
            preferences.swapLanguages(
                currentSourceCode = state.sourceLanguage.code,
                currentTargetCode = state.targetLanguage.code
            )
        }
    }

    override fun onSelectLanguagePair(pair: LanguagePair) {
        lastRecognizedSubtitle = ""
        overlayCanvasView?.clearAllOverlays()
        ServiceStateHolder.setComicOverlayVisible(false)

        lifecycleScope.launch {
            preferences.setLanguagePair(pair.sourceCode, pair.targetCode)
        }
    }

    override fun onStopService() {
        stopServiceCleanly()
    }

    // ================= Foreground Notification & Cleanup =================

    private fun promoteToForeground() {
        val notification = buildForegroundNotification()
        val hasRecordAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val fgsType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                if (hasRecordAudio) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            else -> 0
        }

        ServiceCompat.startForeground(
            this,
            ScreenTranslatorApp.NOTIFICATION_ID,
            notification,
            fgsType
        )
    }

    private fun refreshForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(ScreenTranslatorApp.NOTIFICATION_ID, buildForegroundNotification())
    }

    private fun buildForegroundNotification(): Notification {
        val runtimeState = ServiceStateHolder.state.value

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_SERVICE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modeDesc = when (runtimeState.mode) {
            TranslationMode.SUBTITLE -> getString(R.string.notification_text_subtitle_mode)
            TranslationMode.AUDIO -> getString(R.string.notification_text_audio_mode)
            TranslationMode.COMIC -> getString(R.string.notification_text_comic_mode)
        }
        val langPair = "${runtimeState.sourceLanguage.shortCode} → ${runtimeState.targetLanguage.shortCode}"
        val activeBadge = when {
            runtimeState.mode == TranslationMode.SUBTITLE && runtimeState.isTranslating -> "Đang dịch phụ đề"
            runtimeState.mode == TranslationMode.AUDIO && runtimeState.isTranslating -> "Đang nghe phim"
            runtimeState.mode == TranslationMode.COMIC && runtimeState.isComicBusy -> "Đang dịch truyện"
            else -> "Sẵn sàng"
        }

        return NotificationCompat.Builder(this, ScreenTranslatorApp.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_translate_notification)
            .setContentTitle("${getString(R.string.notification_title_running)} ($langPair • $activeBadge)")
            .setContentText(modeDesc)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                getString(R.string.action_stop_service),
                stopPendingIntent
            )
            .build()
    }

    private fun toggleMode(current: TranslationMode): TranslationMode {
        return when (current) {
            TranslationMode.SUBTITLE -> TranslationMode.AUDIO
            TranslationMode.AUDIO -> TranslationMode.COMIC
            TranslationMode.COMIC -> TranslationMode.SUBTITLE
        }
    }

    private fun stopServiceCleanly() {
        releaseSessionResources()
        ServiceStateHolder.setServiceRunning(false)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun releaseSessionResources() {
        stopVideoPollingLoop()
        comicTranslateJob?.cancel()
        comicTranslateJob = null
        audioTranslateJob?.cancel()
        audioTranslateJob = null
        transientBannerJob?.cancel()
        transientBannerJob = null
        warmUpJob?.cancel()
        warmUpJob = null

        isAudioEngineRunning = false
        audioSpeechManager?.release()
        audioSpeechManager = null

        floatingControlView?.let { view ->
            if (view.isAttachedToWindow) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
        floatingControlView = null

        roiSelectionView?.let { view ->
            if (view.isAttachedToWindow) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
        roiSelectionView = null

        overlayCanvasView?.let { view ->
            if (view.isAttachedToWindow) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
        overlayCanvasView = null

        screenCaptureManager?.release()
        screenCaptureManager = null

        ocrProcessor?.close()
        ocrProcessor = null

        translatorRepository?.close()
        translatorRepository = null
    }

    override fun onDestroy() {
        releaseSessionResources()
        ServiceStateHolder.setServiceRunning(false)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenTranslateService"

        private const val VIDEO_SCAN_INTERVAL_MS = 280L
        private const val AUDIO_PARTIAL_DEBOUNCE_MS = 120L
        private const val SUBTITLE_SIMILARITY_THRESHOLD = 0.85

        const val ACTION_START = "com.screentranslator.app.action.START"
        const val ACTION_STOP = "com.screentranslator.app.action.STOP"
        const val ACTION_TOGGLE_TRANSLATION = "com.screentranslator.app.action.TOGGLE_TRANSLATION"
        const val ACTION_SWITCH_MODE = "com.screentranslator.app.action.SWITCH_MODE"
        const val ACTION_UPDATE_LANGUAGE = "com.screentranslator.app.action.UPDATE_LANGUAGE"

        const val EXTRA_RESULT_CODE = "extra_media_projection_result_code"
        const val EXTRA_RESULT_DATA = "extra_media_projection_result_data"
        const val EXTRA_MODE = "extra_translation_mode"
        const val EXTRA_SOURCE_LANG = "extra_source_language"
        const val EXTRA_TARGET_LANG = "extra_target_language"

        private const val REQUEST_CODE_OPEN_APP = 2001
        private const val REQUEST_CODE_STOP_SERVICE = 2002

        fun startWithProjection(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, ScreenTranslateService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenTranslateService::class.java)
            context.stopService(intent)
        }
    }
}
