package com.screentranslator.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.screentranslator.app.R
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.TranslationMode
import com.screentranslator.app.service.ServiceRuntimeState
import kotlin.math.abs
import kotlin.math.max

/**
 * Giao diện điều khiển nổi (Floating Control UI) qua WindowManager:
 * - Chế độ thu gọn: Nút nổi (Floating Bubble) kéo thả tự do trên màn hình, tự phát sáng viền khi đang dịch.
 * - Chế độ mở rộng (khi chạm vào nút nổi):
 *   + Bật / Tắt chế độ dịch (Video Mode) hoặc nút "Dịch trang này" + "Xóa lớp dịch" (Comic Mode).
 *   + Khóa / Mở khóa khung ROI cho Video Mode.
 *   + Chuyển đổi nhanh giữa Chế độ Video (Subtitle Mode) và Chế độ Truyện tranh (Comic Mode).
 *   + Đảo chiều nhanh Ngôn ngữ Nguồn ⇄ Ngôn ngữ Đích.
 *   + Chọn nhanh 5 cặp ngôn ngữ dùng gần nhất.
 *   + Nút tắt hoàn toàn Service.
 */
class FloatingControlView(
    context: Context,
    private val windowManager: WindowManager,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onToggleVideoTranslation()
        fun onToggleRoiLock()
        fun onToggleAudioSource()
        fun onTranslateComicPage()
        fun onClearComicOverlay()
        fun onSwitchMode(mode: TranslationMode)
        fun onSwapLanguages()
        fun onSelectLanguagePair(pair: LanguagePair)
        fun onStopService()
    }

    private var layoutParamsRef: WindowManager.LayoutParams? = null
    private var isMenuExpanded = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // Các View con
    private val bubbleContainer: FrameLayout
    private val bubbleBgDrawable: GradientDrawable
    private val bubbleModeBadge: TextView

    private val menuPanel: LinearLayout
    private val headerLangTitle: TextView
    private val modeVideoBtn: TextView
    private val modeAudioBtn: TextView
    private val modeComicBtn: TextView

    private val videoControlsRow: LinearLayout
    private val toggleTranslateBtn: TextView
    private val toggleRoiLockBtn: TextView

    private val audioControlsRow: LinearLayout
    private val toggleAudioListenBtn: TextView
    private val toggleAudioSourceBtn: TextView

    private val comicControlsRow: LinearLayout
    private val translatePageBtn: TextView
    private val clearComicBtn: TextView

    private val currentPairLabel: TextView
    private val swapLangBtn: TextView
    private val recentPairsRow1: LinearLayout
    private val recentPairsRow2: LinearLayout
    private val statusHintText: TextView

    init {
        // 1. Khởi tạo Nút nổi thu gọn (Floating Bubble)
        bubbleBgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(235, 15, 23, 42))
            setStroke(dpInt(2.5f), Color.rgb(56, 189, 248))
        }

        val bubbleSize = dpInt(54f)
        bubbleContainer = FrameLayout(context).apply {
            background = bubbleBgDrawable
            elevation = dp(6f)
        }

        val iconView = ImageView(context).apply {
            setImageDrawable(ContextCompat.getDrawable(context, R.drawable.ic_translate_notification))
            setColorFilter(Color.WHITE)
        }
        bubbleContainer.addView(
            iconView,
            LayoutParams(dpInt(26f), dpInt(26f), Gravity.CENTER)
        )

        bubbleModeBadge = TextView(context).apply {
            text = "V"
            setTextColor(Color.rgb(15, 23, 42))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(56, 189, 248))
            }
        }
        bubbleContainer.addView(
            bubbleModeBadge,
            LayoutParams(dpInt(18f), dpInt(18f), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dpInt(1f)
                bottomMargin = dpInt(1f)
            }
        )

        addView(bubbleContainer, LayoutParams(bubbleSize, bubbleSize))

        // 2. Khởi tạo Menu điều khiển mở rộng
        menuPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dpInt(14f), dpInt(12f), dpInt(14f), dpInt(12f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18f)
                setColor(Color.argb(244, 15, 23, 42))
                setStroke(dpInt(1.2f), Color.argb(95, 148, 163, 184))
            }
            elevation = dp(8f)
        }

        // 2.1 Thanh tiêu đề (hỗ trợ kéo thả cả bảng menu + nút Thu gọn)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerLangTitle = TextView(context).apply {
            text = "Screen Translator"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeMenuBtn = createPillButton(
            text = "✕",
            bgColor = Color.argb(60, 148, 163, 184),
            textColor = Color.WHITE,
            horizontalPadDp = 10f,
            verticalPadDp = 4f
        ).apply {
            setOnClickListener { collapseMenu() }
        }
        headerRow.addView(headerLangTitle)
        headerRow.addView(closeMenuBtn)
        menuPanel.addView(headerRow)

        addVerticalSpace(menuPanel, 10f)

        // 2.2 Chuyển đổi 3 Chế độ: Phụ đề Video | Nghe phim (Giọng nói) | Truyện tranh
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        modeVideoBtn = createPillButton(
            text = "🎬 Phụ đề",
            bgColor = Color.rgb(2, 132, 199),
            textColor = Color.WHITE,
            horizontalPadDp = 6f,
            fontSizeSp = 11f
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpInt(3f)
            }
            setOnClickListener { callbacks.onSwitchMode(TranslationMode.SUBTITLE) }
        }
        modeAudioBtn = createPillButton(
            text = "🎙️ Nghe phim",
            bgColor = Color.rgb(51, 65, 85),
            textColor = Color.rgb(203, 213, 225),
            horizontalPadDp = 6f,
            fontSizeSp = 11f
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(3f)
                marginEnd = dpInt(3f)
            }
            setOnClickListener { callbacks.onSwitchMode(TranslationMode.AUDIO) }
        }
        modeComicBtn = createPillButton(
            text = "📚 Truyện",
            bgColor = Color.rgb(51, 65, 85),
            textColor = Color.rgb(203, 213, 225),
            horizontalPadDp = 6f,
            fontSizeSp = 11f
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(3f)
            }
            setOnClickListener { callbacks.onSwitchMode(TranslationMode.COMIC) }
        }
        modeRow.addView(modeVideoBtn)
        modeRow.addView(modeAudioBtn)
        modeRow.addView(modeComicBtn)
        menuPanel.addView(modeRow)

        addVerticalSpace(menuPanel, 10f)

        // 2.3 Cụm nút chuyên biệt cho Chế độ Video OCR (Bật/Tắt dịch + Khóa/Mở ROI)
        videoControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        toggleTranslateBtn = createPillButton(
            text = "▶ Bật dịch phụ đề",
            bgColor = Color.rgb(16, 185, 129),
            textColor = Color.WHITE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f).apply {
                marginEnd = dpInt(4f)
            }
            setOnClickListener { callbacks.onToggleVideoTranslation() }
        }
        toggleRoiLockBtn = createPillButton(
            text = "🔓 Chỉnh ROI",
            bgColor = Color.rgb(51, 65, 85),
            textColor = Color.WHITE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f).apply {
                marginStart = dpInt(4f)
            }
            setOnClickListener { callbacks.onToggleRoiLock() }
        }
        videoControlsRow.addView(toggleTranslateBtn)
        videoControlsRow.addView(toggleRoiLockBtn)
        menuPanel.addView(videoControlsRow)

        // 2.3b Cụm nút chuyên biệt cho Chế độ Nghe phim (Bật/Tắt nghe + Đổi nguồn Tiếng trong máy / Micro)
        audioControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        toggleAudioListenBtn = createPillButton(
            text = "🎙️ Bắt đầu nghe",
            bgColor = Color.rgb(16, 185, 129),
            textColor = Color.WHITE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dpInt(4f)
            }
            setOnClickListener { callbacks.onToggleVideoTranslation() }
        }
        toggleAudioSourceBtn = createPillButton(
            text = "🎧 Trong máy",
            bgColor = Color.rgb(51, 65, 85),
            textColor = Color.WHITE,
            horizontalPadDp = 8f,
            fontSizeSp = 11.5f
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                marginStart = dpInt(4f)
            }
            setOnClickListener { callbacks.onToggleAudioSource() }
        }
        audioControlsRow.addView(toggleAudioListenBtn)
        audioControlsRow.addView(toggleAudioSourceBtn)
        menuPanel.addView(audioControlsRow)

        // 2.4 Cụm nút chuyên biệt cho Chế độ Truyện tranh ("Dịch trang này" + "Xóa lớp dịch")
        comicControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        translatePageBtn = createPillButton(
            text = "📖 Dịch trang này",
            bgColor = Color.rgb(14, 165, 233),
            textColor = Color.WHITE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f).apply {
                marginEnd = dpInt(4f)
            }
            setOnClickListener {
                collapseMenu()
                callbacks.onTranslateComicPage()
            }
        }
        clearComicBtn = createPillButton(
            text = "🧹 Xóa chữ",
            bgColor = Color.rgb(51, 65, 85),
            textColor = Color.rgb(226, 232, 240)
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply {
                marginStart = dpInt(4f)
            }
            setOnClickListener { callbacks.onClearComicOverlay() }
        }
        comicControlsRow.addView(translatePageBtn)
        comicControlsRow.addView(clearComicBtn)
        menuPanel.addView(comicControlsRow)

        addVerticalSpace(menuPanel, 10f)

        // 2.5 Cặp ngôn ngữ hiện tại + Nút đảo chiều nhanh (Nguồn ⇄ Đích)
        val langSwapRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(10f), dpInt(7f), dpInt(8f), dpInt(7f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10f)
                setColor(Color.rgb(30, 41, 59))
            }
        }
        currentPairLabel = TextView(context).apply {
            text = "Tiếng Anh → Tiếng Việt"
            setTextColor(Color.rgb(226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        swapLangBtn = createPillButton(
            text = "⇄ Đảo",
            bgColor = Color.rgb(56, 189, 248),
            textColor = Color.rgb(15, 23, 42),
            horizontalPadDp = 10f,
            verticalPadDp = 5f
        ).apply {
            setOnClickListener { callbacks.onSwapLanguages() }
        }
        langSwapRow.addView(currentPairLabel)
        langSwapRow.addView(swapLangBtn)
        menuPanel.addView(langSwapRow)

        addVerticalSpace(menuPanel, 8f)

        // 2.6 Chọn nhanh 5 cặp ngôn ngữ dùng gần nhất
        val recentHeader = TextView(context).apply {
            text = "5 cặp ngôn ngữ gần nhất:"
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        menuPanel.addView(recentHeader)
        addVerticalSpace(menuPanel, 5f)

        recentPairsRow1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        recentPairsRow2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        menuPanel.addView(recentPairsRow1)
        addVerticalSpace(menuPanel, 4f)
        menuPanel.addView(recentPairsRow2)

        // 2.7 Dòng trạng thái tải model / tiến độ
        statusHintText = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.rgb(56, 189, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dpInt(6f), 0, 0)
        }
        menuPanel.addView(statusHintText)

        addVerticalSpace(menuPanel, 10f)

        // 2.8 Nút tắt hoàn toàn Service
        val stopServiceBtn = createPillButton(
            text = "⏻ Tắt hoàn toàn dịch vụ",
            bgColor = Color.argb(45, 248, 113, 113),
            textColor = Color.rgb(252, 165, 165),
            strokeColor = Color.argb(120, 248, 113, 113)
        ).apply {
            setOnClickListener { callbacks.onStopService() }
        }
        menuPanel.addView(
            stopServiceBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        addView(
            menuPanel,
            LayoutParams(dpInt(272f), LayoutParams.WRAP_CONTENT)
        )

        // Gắn xử lý kéo thả cho cả Nút nổi lẫn Thanh tiêu đề của Menu
        attachDragAndTapHandler(bubbleContainer, onTap = { expandMenu() })
        attachDragAndTapHandler(headerRow, onTap = null)
    }

    fun bindLayoutParams(params: WindowManager.LayoutParams) {
        layoutParamsRef = params
    }

    fun expandMenu() {
        if (isMenuExpanded) return
        isMenuExpanded = true
        bubbleContainer.visibility = View.GONE
        menuPanel.visibility = View.VISIBLE
        clampInsideScreenAfterResize()
    }

    fun collapseMenu() {
        if (!isMenuExpanded) return
        isMenuExpanded = false
        menuPanel.visibility = View.GONE
        bubbleContainer.visibility = View.VISIBLE
    }

    /**
     * Đồng bộ toàn bộ giao diện nút nổi & bảng menu theo trạng thái thực tế của ServiceStateHolder.
     */
    fun renderState(state: ServiceRuntimeState) {
        val isVideo = state.mode == TranslationMode.SUBTITLE
        val isAudio = state.mode == TranslationMode.AUDIO
        val isComic = state.mode == TranslationMode.COMIC

        // Cập nhật màu viền & nhãn trên nút nổi thu gọn
        bubbleModeBadge.text = when (state.mode) {
            TranslationMode.SUBTITLE -> "V"
            TranslationMode.AUDIO -> "A"
            TranslationMode.COMIC -> "C"
        }
        val ringColor = when {
            state.isComicBusy || ((isVideo || isAudio) && state.isTranslating) -> Color.rgb(16, 185, 129)
            state.hasComicOverlayVisible -> Color.rgb(56, 189, 248)
            else -> Color.rgb(148, 163, 184)
        }
        bubbleBgDrawable.setStroke(dpInt(2.5f), ringColor)
        (bubbleModeBadge.background as? GradientDrawable)?.setColor(ringColor)

        // Cập nhật 3 nút chế độ
        stylePillButton(
            modeVideoBtn,
            bgColor = if (isVideo) Color.rgb(2, 132, 199) else Color.rgb(51, 65, 85),
            textColor = if (isVideo) Color.WHITE else Color.rgb(203, 213, 225)
        )
        stylePillButton(
            modeAudioBtn,
            bgColor = if (isAudio) Color.rgb(2, 132, 199) else Color.rgb(51, 65, 85),
            textColor = if (isAudio) Color.WHITE else Color.rgb(203, 213, 225)
        )
        stylePillButton(
            modeComicBtn,
            bgColor = if (isComic) Color.rgb(2, 132, 199) else Color.rgb(51, 65, 85),
            textColor = if (isComic) Color.WHITE else Color.rgb(203, 213, 225)
        )

        videoControlsRow.visibility = if (isVideo) View.VISIBLE else View.GONE
        audioControlsRow.visibility = if (isAudio) View.VISIBLE else View.GONE
        comicControlsRow.visibility = if (isComic) View.VISIBLE else View.GONE

        if (isVideo) {
            if (state.isTranslating) {
                toggleTranslateBtn.text = "⏸ Tạm dừng dịch"
                stylePillButton(toggleTranslateBtn, Color.rgb(245, 158, 11), Color.rgb(15, 23, 42))
            } else {
                toggleTranslateBtn.text = "▶ Bật dịch phụ đề"
                stylePillButton(toggleTranslateBtn, Color.rgb(16, 185, 129), Color.WHITE)
            }

            if (state.isRoiLocked) {
                toggleRoiLockBtn.text = "🔒 Mở khóa ROI"
                stylePillButton(toggleRoiLockBtn, Color.rgb(2, 132, 199), Color.WHITE)
            } else {
                toggleRoiLockBtn.text = "🔓 Khóa ROI"
                stylePillButton(toggleRoiLockBtn, Color.rgb(51, 65, 85), Color.WHITE)
            }
        } else if (isAudio) {
            if (state.isTranslating) {
                toggleAudioListenBtn.text = "⏸ Dừng nghe"
                stylePillButton(toggleAudioListenBtn, Color.rgb(245, 158, 11), Color.rgb(15, 23, 42))
            } else {
                toggleAudioListenBtn.text = "🎙️ Bắt đầu nghe"
                stylePillButton(toggleAudioListenBtn, Color.rgb(16, 185, 129), Color.WHITE)
            }
            toggleAudioSourceBtn.text = state.audioCaptureSource.labelVi
        } else {
            translatePageBtn.isEnabled = !state.isComicBusy
            translatePageBtn.text = if (state.isComicBusy) "⏳ Đang quét..." else "📖 Dịch trang này"
            clearComicBtn.alpha = if (state.hasComicOverlayVisible) 1f else 0.55f
        }

        // Cặp ngôn ngữ hiện tại
        currentPairLabel.text = "${state.sourceLanguage.displayNameVi} → ${state.targetLanguage.displayNameVi}"
        headerLangTitle.text = "Dịch màn hình (${state.sourceLanguage.shortCode}→${state.targetLanguage.shortCode})"

        // Render 5 cặp ngôn ngữ gần nhất (chia thành 2 hàng gọn gàng: 3 chip hàng trên + 2 chip hàng dưới)
        val pairs = state.recentPairs.take(5)
        val activePair = LanguagePair(state.sourceLanguage.code, state.targetLanguage.code)
        populateRecentChips(recentPairsRow1, pairs.take(3), activePair)
        populateRecentChips(recentPairsRow2, pairs.drop(3), activePair)
        recentPairsRow2.visibility = if (pairs.size > 3) View.VISIBLE else View.GONE

        // Trạng thái tải gói ngôn ngữ / thông báo
        if (!state.statusMessage.isNullOrBlank()) {
            statusHintText.visibility = View.VISIBLE
            statusHintText.text = state.statusMessage
        } else {
            statusHintText.visibility = View.GONE
        }
    }

    private fun populateRecentChips(
        row: LinearLayout,
        pairs: List<LanguagePair>,
        activePair: LanguagePair
    ) {
        row.removeAllViews()
        pairs.forEachIndexed { index, pair ->
            val isSelected = pair == activePair
            val chip = createPillButton(
                text = pair.shortLabel,
                bgColor = if (isSelected) Color.rgb(2, 132, 199) else Color.rgb(30, 41, 59),
                textColor = if (isSelected) Color.WHITE else Color.rgb(203, 213, 225),
                strokeColor = if (isSelected) Color.rgb(56, 189, 248) else Color.argb(70, 148, 163, 184),
                horizontalPadDp = 8f,
                verticalPadDp = 5f,
                fontSizeSp = 11f
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    if (index > 0) marginStart = dpInt(4f)
                }
                setOnClickListener { callbacks.onSelectLanguagePair(pair) }
            }
            row.addView(chip)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTapHandler(dragHandle: View, onTap: (() -> Unit)?) {
        var downRawX = 0f
        var downRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var isDragging = false

        dragHandle.setOnTouchListener { _, event ->
            val params = layoutParamsRef ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startWinX = params.x
                    startWinY = params.y
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (screenW, screenH) = queryScreenSize()
                        val viewW = max(width, dpInt(54f))
                        val viewH = max(height, dpInt(54f))
                        params.x = (startWinX + dx.toInt()).coerceIn(0, max(0, screenW - viewW))
                        params.y = (startWinY + dy.toInt()).coerceIn(0, max(0, screenH - viewH))
                        if (isAttachedToWindow) {
                            runCatching { windowManager.updateViewLayout(this@FloatingControlView, params) }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        onTap?.invoke()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun clampInsideScreenAfterResize() {
        post {
            val params = layoutParamsRef ?: return@post
            if (!isAttachedToWindow) return@post
            val (screenW, screenH) = queryScreenSize()
            val newX = params.x.coerceIn(0, max(0, screenW - width))
            val newY = params.y.coerceIn(0, max(0, screenH - height))
            if (newX != params.x || newY != params.y) {
                params.x = newX
                params.y = newY
                runCatching { windowManager.updateViewLayout(this, params) }
            }
        }
    }

    private fun createPillButton(
        text: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int? = null,
        horizontalPadDp: Float = 10f,
        verticalPadDp: Float = 8f,
        fontSizeSp: Float = 12f
    ): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                dpInt(horizontalPadDp),
                dpInt(verticalPadDp),
                dpInt(horizontalPadDp),
                dpInt(verticalPadDp)
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10f)
                setColor(bgColor)
                if (strokeColor != null) {
                    setStroke(dpInt(1f), strokeColor)
                }
            }
        }
    }

    private fun stylePillButton(button: TextView, bgColor: Int, textColor: Int) {
        button.setTextColor(textColor)
        (button.background as? GradientDrawable)?.setColor(bgColor)
    }

    private fun addVerticalSpace(parent: LinearLayout, heightDp: Float) {
        parent.addView(View(context), LinearLayout.LayoutParams(1, dpInt(heightDp)))
    }

    private fun queryScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun dpInt(value: Float): Int = dp(value).toInt()

    companion object {
        fun createInitialLayoutParams(context: Context): WindowManager.LayoutParams {
            val dm = context.resources.displayMetrics
            val initX = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, dm).toInt()
            val initY = (dm.heightPixels * 0.25f).toInt()

            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initX
                y = initY
            }
        }
    }
}
