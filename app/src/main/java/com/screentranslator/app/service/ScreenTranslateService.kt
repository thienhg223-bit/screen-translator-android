package com.screentranslator.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import com.screentranslator.app.capture.ScreenCaptureManager
import com.screentranslator.app.data.TranslationPreferences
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
 * Foreground Service điều phối toàn bộ luồng dịch màn hình thời gian thực:
 * - Quản lý vòng đời MediaProjection chuẩn Android 10–14+ (startForeground -> getMediaProjection -> registerCallback -> createVirtualDisplay).
 * - Quản lý 3 lớp phủ trên WindowManager: OverlayCanvasView (xuyên cảm ứng), RoiSelectionView và FloatingControlView.
 * - Vận hành luồng Video Mode (quét định kỳ ~1.3 lần/giây trong vùng ROI, bỏ qua câu trùng > 85%).
 * - Vận hành luồng Comic Mode (quét toàn màn hình theo yêu cầu, gom nhóm bóng thoại, lấy màu viền & vẽ auto-size text).
 */
class ScreenTranslateService : LifecycleService(), FloatingControlView.Callbacks {

    private lateinit var preferences: TranslationPreferences
    private lateinit var windowManager: WindowManager

    private var screenCaptureManager: ScreenCaptureManager? = null
    private var ocrProcessor: OcrProcessor? = null
    private var translatorRepository: TranslatorRepository? = null

    private var overlayCanvasView: OverlayCanvasView? = null
    private var roiSelectionView: RoiSelectionView? = null
    private var floatingControlView: FloatingControlView? = null

    private var videoPollingJob: Job? = null
    private var comicTranslateJob: Job? = null
    private var transientBannerJob: Job? = null

    private var lastRecognizedSubtitle: String = ""
    private var lastSubtitlePairKey: String = ""
    private var consecutiveEmptyRoiFrames: Int = 0

    override fun onCreate() {
        super.onCreate()
        preferences = TranslationPreferences(applicationContext)
        windowManager = getSystemService(WindowManager::class.java)

        // 1. Lắng nghe thay đổi cấu hình từ DataStore (ngôn ngữ, chế độ, 5 cặp gần nhất)
        lifecycleScope.launch {
            preferences.configFlow.collectLatest { config ->
                val prevPair = "${ServiceStateHolder.state.value.sourceLanguage.code}->${ServiceStateHolder.state.value.targetLanguage.code}"
                val nextPair = "${config.sourceLanguage.code}->${config.targetLanguage.code}"
                if (prevPair != nextPair) {
                    // Cho phép dịch lại ngay câu phụ đề hiện tại bằng cặp ngôn ngữ mới
                    lastRecognizedSubtitle = ""
                    lastSubtitlePairKey = ""
                }

                ServiceStateHolder.updateConfig(
                    mode = config.translationMode,
                    sourceLanguage = config.sourceLanguage,
                    targetLanguage = config.targetLanguage,
                    recentPairs = config.recentPairs
                )
            }
        }

        // 2. Đồng bộ trạng thái sang Overlay Views, vòng lặp Video Mode và Notification
        lifecycleScope.launch {
            ServiceStateHolder.state.collectLatest { state ->
                syncUiWithRuntimeState(state)
            }
        }

        // 3. Nếu người dùng xóa gói ngôn ngữ trong MainActivity, cập nhật lại bộ kiểm tra model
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

        // BẮT BUỘC TRÊN ANDROID 14+:
        // Gọi startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) TRƯỚC KHI gọi getMediaProjection().
        try {
            promoteToForeground()
        } catch (se: SecurityException) {
            Log.e(TAG, "Không thể đưa Service lên Foreground mediaProjection", se)
            stopServiceCleanly()
            return
        }

        // Nếu đang có phiên cũ thì giải phóng gọn trước khi gắn phiên mới
        releaseSessionResources()

        val capture = ScreenCaptureManager(
            context = applicationContext,
            onProjectionStopped = {
                // Người dùng tắt chia sẻ màn hình từ thanh trạng thái hệ thống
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

        attachOverlaysToWindowManager()

        val initialMode = ServiceStateHolder.state.value.mode
        ServiceStateHolder.setServiceRunning(true)
        // Ở Chế độ Video, bật sẵn trạng thái quét phụ đề để người dùng thấy kết quả ngay khi đặt khung ROI
        ServiceStateHolder.setTranslating(initialMode == TranslationMode.SUBTITLE)
    }

    /**
     * Gắn 3 lớp phủ theo đúng thứ tự Z-order trên WindowManager:
     * 1. Dưới cùng: OverlayCanvasView (FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE) vẽ phụ đề & bóng thoại truyện.
     * 2. Ở giữa: RoiSelectionView (chỉ hiện ở Video Mode để kéo thả / co giãn vùng phụ đề).
     * 3. Trên cùng: FloatingControlView (nút nổi & menu điều khiển nhanh).
     */
    private fun attachOverlaysToWindowManager() {
        val canvasView = OverlayCanvasView(this)
        windowManager.addView(canvasView, OverlayCanvasView.createWindowLayoutParams())
        overlayCanvasView = canvasView

        val roiParams = RoiSelectionView.createInitialLayoutParams(this, windowManager)
        val roiView = RoiSelectionView(
            context = this,
            windowManager = windowManager,
            onRoiChanged = { outerScreenRect ->
                overlayCanvasView?.updateRoiAvoidanceRect(outerScreenRect)
            }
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
        roiSelectionView?.apply {
            visibility = if (isVideoMode) View.VISIBLE else View.GONE
            setLocked(state.isRoiLocked)
            if (isVideoMode) {
                overlayCanvasView?.updateRoiAvoidanceRect(getOuterScreenRect())
            }
        }

        if (isVideoMode && state.isTranslating) {
            ensureVideoPollingLoopRunning()
        } else {
            stopVideoPollingLoop()
            if (isVideoMode && !state.isTranslating) {
                overlayCanvasView?.updateSubtitle(null)
            }
        }

        refreshForegroundNotification()
    }

    /**
     * Luồng Chế độ Video (Subtitle Mode):
     * - Chụp & quét OCR định kỳ 750ms/lần (~1.33 lần/giây) chỉ trong vùng lõi ROI đã cắt.
     * - So sánh độ tương đồng Levenshtein với câu trước (> 85% thì bỏ qua không dịch lại).
     * - Tận dụng LruCache trong TranslatorRepository để hiển thị tức thì câu quen thuộc.
     */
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

        if (roiView.visibility != View.VISIBLE || roiView.width <= 16 || roiView.height <= 16) {
            return
        }

        overlayCanvasView?.updateRoiAvoidanceRect(roiView.getOuterScreenRect())
        val cropScreenRect = roiView.getInnerCropScreenRect()

        val roiBitmap = capture.captureRoiBitmap(
            roiRect = cropScreenRect,
            isScreenCoordinates = true
        ) ?: return

        val recognizedText = try {
            ocr.recognizeSubtitle(roiBitmap, state.sourceLanguage.ocrScript)
        } finally {
            // Bắt buộc giải phóng Bitmap vùng ROI ngay sau khi OCR xong để tránh OOM
            if (!roiBitmap.isRecycled) {
                roiBitmap.recycle()
            }
        }

        if (recognizedText.isBlank()) {
            consecutiveEmptyRoiFrames++
            if (consecutiveEmptyRoiFrames >= 2) {
                lastRecognizedSubtitle = ""
                overlayCanvasView?.updateSubtitle(null)
            }
            return
        }

        consecutiveEmptyRoiFrames = 0
        val currentPairKey = "${state.sourceLanguage.code}->${state.targetLanguage.code}"

        // Nếu câu OCR mới giống > 85% câu vừa dịch ở cùng cặp ngôn ngữ thì bỏ qua để tiết kiệm CPU/Pin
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
                    overlayCanvasView?.updateSubtitle(translated)
                }
            }
            .onFailure {
                showTemporaryBanner("Chưa thể tải gói ngôn ngữ. Hãy kiểm tra kết nối mạng.")
            }
    }

    /**
     * Luồng Chế độ Truyện tranh (Comic Mode) theo yêu cầu ("Dịch trang này"):
     * 1. Ẩn tạm nút nổi & lớp chữ cũ trong ~95ms để chụp trang truyện sạch 100%.
     * 2. Quét OCR toàn màn hình, gom nhóm các dòng trong cùng khung thoại & lấy mẫu màu viền.
     * 3. Dịch hàng loạt qua TranslatorRepository (có LruCache + tự động tải model nếu thiếu).
     * 4. Vẽ đè lớp nền + chữ tiếng Việt auto-size lên đúng vị trí Rect gốc trên OverlayCanvasView.
     */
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
                // Ẩn lớp chữ cũ và nút nổi trước khi chụp để ảnh chụp không bị dính giao diện của chính app
                overlayCanvasView?.clearAllOverlays()
                overlayCanvasView?.setStatusBanner(null)
                floatingControlView?.visibility = View.INVISIBLE

                delay(95)

                val fullBitmap = capture.captureFullScreenBitmap()

                // Khôi phục lại nút nổi ngay sau khi chụp xong khung hình
                floatingControlView?.visibility = View.VISIBLE

                if (fullBitmap == null) {
                    showTemporaryBanner("Không chụp được khung hình, vui lòng bấm thử lại.")
                    return@launch
                }

                overlayCanvasView?.setStatusBanner("⏳ Đang nhận diện & dịch trang truyện...")

                val systemInsets = capture.querySystemBarInsets()
                val clusters = try {
                    ocr.recognizeAndGroupComicPage(
                        fullScreenBitmap = fullBitmap,
                        script = state.sourceLanguage.ocrScript,
                        topSystemInsetPx = systemInsets.top,
                        bottomSystemInsetPx = systemInsets.bottom
                    )
                } finally {
                    // Giải phóng ngay Bitmap toàn màn hình (~10MB) sau khi OCR & lấy mẫu màu xong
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
                val batchResult = translator.translateBatch(
                    texts = sourceTexts,
                    sourceLangCode = state.sourceLanguage.code,
                    targetLangCode = state.targetLanguage.code,
                    onDownloadStateChanged = { downloading, msg ->
                        ServiceStateHolder.setDownloadingModel(downloading, msg)
                    }
                )

                overlayCanvasView?.setStatusBanner(null)

                batchResult
                    .onSuccess { translatedList ->
                        val overlays = clusters.mapIndexedNotNull { idx, cluster ->
                            val viText = translatedList.getOrNull(idx)?.trim().orEmpty()
                            if (viText.isEmpty()) null
                            else TranslatedTextOverlay(
                                originalText = cluster.combinedText,
                                translatedText = viText,
                                boundingBox = cluster.boundingBox,
                                backgroundColor = cluster.backgroundColor,
                                textColor = cluster.textColor
                            )
                        }

                        if (ServiceStateHolder.state.value.mode == TranslationMode.COMIC) {
                            overlayCanvasView?.showComicOverlays(overlays)
                            ServiceStateHolder.setComicOverlayVisible(overlays.isNotEmpty())
                        }
                    }
                    .onFailure {
                        showTemporaryBanner("Tải gói dịch thất bại. Vui lòng kiểm tra kết nối Internet.")
                    }
            } finally {
                floatingControlView?.visibility = View.VISIBLE
                ServiceStateHolder.setComicBusy(false)
            }
        }
    }

    private fun showTemporaryBanner(message: String, durationMs: Long = 2600L) {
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
            overlayCanvasView?.updateSubtitle(null)
        }
    }

    override fun onToggleRoiLock() {
        val nextLock = !ServiceStateHolder.state.value.isRoiLocked
        ServiceStateHolder.setRoiLocked(nextLock)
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
        ServiceStateHolder.setComicBusy(false)
        ServiceStateHolder.setComicOverlayVisible(false)
        overlayCanvasView?.clearAllOverlays()

        // Khi chuyển sang Video Mode thì bật sẵn quét phụ đề; sang Comic Mode thì chờ người dùng bấm "Dịch trang này"
        ServiceStateHolder.setTranslating(mode == TranslationMode.SUBTITLE)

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
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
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
            TranslationMode.COMIC -> getString(R.string.notification_text_comic_mode)
        }
        val langPair = "${runtimeState.sourceLanguage.shortCode} → ${runtimeState.targetLanguage.shortCode}"
        val activeBadge = when {
            runtimeState.mode == TranslationMode.SUBTITLE && runtimeState.isTranslating -> "Đang dịch phụ đề"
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
        return if (current == TranslationMode.SUBTITLE) {
            TranslationMode.COMIC
        } else {
            TranslationMode.SUBTITLE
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
        transientBannerJob?.cancel()
        transientBannerJob = null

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

        // Chu kỳ quét phụ đề Video Mode: 750ms (~1.33 lần/giây, nằm trong ngưỡng chuẩn 1–2 lần/giây)
        private const val VIDEO_SCAN_INTERVAL_MS = 750L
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
