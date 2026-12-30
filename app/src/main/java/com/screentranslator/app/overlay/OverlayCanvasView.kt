package com.screentranslator.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.screentranslator.app.model.TranslatedTextOverlay
import com.screentranslator.app.model.TranslationMode
import kotlin.math.max

/**
 * Lớp phủ vẽ kết quả dịch (cho cả Video Mode và Comic Mode) trên toàn màn hình.
 *
 * BẮT BUỘC sử dụng cờ WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE và FLAG_NOT_FOCUSABLE
 * để mọi thao tác chạm, cuộn trang web đọc truyện, hoặc bấm Play/Pause video đi xuyên 100% qua lớp này.
 */
class OverlayCanvasView(context: Context) : View(context) {

    private var currentMode: TranslationMode = TranslationMode.SUBTITLE
    private var subtitleText: String? = null
    private var transientStatusText: String? = null
    private var comicOverlays: List<TranslatedTextOverlay> = emptyList()

    // Vùng ROI hiện tại (theo tọa độ màn hình vật lý) để thanh phụ đề tự tránh đè lên vùng đang quét OCR
    private var roiScreenRect: Rect? = null

    private val windowLocationOnScreen = IntArray(2)

    private val subtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42) // Nền đen/xám xanh đậm mờ cố định
        style = Paint.Style.FILL
    }

    private val subtitleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private val subtitleTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(16f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setShadowLayer(dp(2f), 0f, dp(1f), Color.BLACK)
    }

    private val comicBoxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val comicBoxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(45, 15, 23, 42)
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
    }

    private val comicTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val statusTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
        textSize = sp(12.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val reusableRectF = RectF()

    fun setMode(mode: TranslationMode) {
        if (currentMode != mode) {
            currentMode = mode
            if (mode == TranslationMode.SUBTITLE) {
                comicOverlays = emptyList()
            } else {
                subtitleText = null
            }
            postInvalidateOnAnimation()
        }
    }

    fun updateSubtitle(translatedText: String?) {
        val cleaned = translatedText?.trim()?.takeIf { it.isNotEmpty() }
        if (subtitleText != cleaned) {
            subtitleText = cleaned
            postInvalidateOnAnimation()
        }
    }

    fun updateRoiAvoidanceRect(screenRect: Rect?) {
        roiScreenRect = screenRect?.let { Rect(it) }
        if (currentMode == TranslationMode.SUBTITLE && !subtitleText.isNullOrEmpty()) {
            postInvalidateOnAnimation()
        }
    }

    fun showComicOverlays(overlays: List<TranslatedTextOverlay>) {
        comicOverlays = overlays
        postInvalidateOnAnimation()
    }

    fun clearAllOverlays() {
        subtitleText = null
        comicOverlays = emptyList()
        postInvalidateOnAnimation()
    }

    fun setStatusBanner(message: String?) {
        val cleaned = message?.trim()?.takeIf { it.isNotEmpty() }
        if (transientStatusText != cleaned) {
            transientStatusText = cleaned
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        // Xác định độ lệch thực tế của cửa sổ lớp phủ so với gốc (0, 0) vật lý của màn hình (Status/Nav Bar)
        getLocationOnScreen(windowLocationOnScreen)
        val offsetX = windowLocationOnScreen[0]
        val offsetY = windowLocationOnScreen[1]

        when (currentMode) {
            TranslationMode.SUBTITLE -> drawFixedSubtitleBar(canvas, offsetX, offsetY)
            TranslationMode.COMIC -> drawComicSpeechBubbles(canvas, offsetX, offsetY)
        }

        drawTransientStatusIfNeeded(canvas)
    }

    /**
     * Vẽ thanh phụ đề nền đen mờ cố định ở phía dưới màn hình.
     * Tự động dời lên phía trên khung ROI nếu người dùng kéo khung ROI trùng vào vị trí mặc định ở đáy,
     * ngăn chặn tuyệt đối hiện tượng vòng lặp chụp dính lại chính chữ tiếng Việt vừa dịch.
     */
    private fun drawFixedSubtitleBar(canvas: Canvas, windowOffsetX: Int, windowOffsetY: Int) {
        val text = subtitleText ?: return
        val horizontalMargin = dp(18f).toInt()
        val padH = dp(16f).toInt()
        val padV = dp(10f).toInt()

        val maxBarWidth = (width - horizontalMargin * 2).coerceAtLeast(dp(140f).toInt())
        val maxTextWidth = (maxBarWidth - padH * 2).coerceAtLeast(dp(100f).toInt())

        subtitleTextPaint.textSize = sp(16f)
        val staticLayout = buildStaticLayout(
            text = text,
            paint = subtitleTextPaint,
            width = maxTextWidth,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 1.08f
        )

        var actualLineMaxWidth = 0f
        for (i in 0 until staticLayout.lineCount) {
            actualLineMaxWidth = max(actualLineMaxWidth, staticLayout.getLineWidth(i))
        }

        val barWidth = (actualLineMaxWidth.toInt() + padH * 2)
            .coerceIn(dp(160f).toInt().coerceAtMost(maxBarWidth), maxBarWidth)
        val barHeight = staticLayout.height + padV * 2

        val barLeft = (width - barWidth) / 2f
        val defaultBottomMargin = dp(56f)
        var barTop = height - defaultBottomMargin - barHeight
        var barBottom = barTop + barHeight

        // Kiểm tra tránh vùng ROI đang quét OCR
        roiScreenRect?.let { roiScreen ->
            val roiLocalLeft = (roiScreen.left - windowOffsetX).toFloat()
            val roiLocalTop = (roiScreen.top - windowOffsetY).toFloat()
            val roiLocalRight = (roiScreen.right - windowOffsetX).toFloat()
            val roiLocalBottom = (roiScreen.bottom - windowOffsetY).toFloat()

            val intersectsHorizontally = barLeft < roiLocalRight && (barLeft + barWidth) > roiLocalLeft
            val intersectsVertically = barTop < (roiLocalBottom + dp(8f)) && barBottom > (roiLocalTop - dp(8f))

            if (intersectsHorizontally && intersectsVertically) {
                val aboveTop = roiLocalTop - dp(14f) - barHeight
                if (aboveTop >= dp(32f)) {
                    barTop = aboveTop
                    barBottom = barTop + barHeight
                } else {
                    val belowTop = roiLocalBottom + dp(14f)
                    if (belowTop + barHeight <= height - dp(16f)) {
                        barTop = belowTop
                        barBottom = barTop + barHeight
                    }
                }
            }
        }

        reusableRectF.set(barLeft, barTop, barLeft + barWidth, barBottom)
        val corner = dp(14f)
        canvas.drawRoundRect(reusableRectF, corner, corner, subtitleBgPaint)
        canvas.drawRoundRect(reusableRectF, corner, corner, subtitleBorderPaint)

        canvas.save()
        val textStartX = barLeft + (barWidth - maxTextWidth) / 2f
        val textStartY = barTop + padV
        canvas.translate(textStartX, textStartY)
        staticLayout.draw(canvas)
        canvas.restore()
    }

    /**
     * Vẽ các hộp thoại truyện tranh đè chính xác lên tọa độ Rect của chữ gốc:
     * 1. Quy đổi tọa độ màn hình vật lý sang tọa độ Canvas (trừ độ lệch Status/Nav Bar).
     * 2. Tô nền bằng màu trung bình lấy từ viền của Rect.
     * 3. Tự động căn chỉnh kích thước chữ (auto-size text bằng tìm kiếm nhị phân) nằm gọn bên trong Rect.
     */
    private fun drawComicSpeechBubbles(canvas: Canvas, windowOffsetX: Int, windowOffsetY: Int) {
        if (comicOverlays.isEmpty()) return

        val cornerRadius = dp(4f)
        val innerPad = dp(2.5f)
        val minTextPx = sp(7.5f)
        val maxTextPx = sp(20f)

        for (item in comicOverlays) {
            val localLeft = (item.boundingBox.left - windowOffsetX).toFloat()
            val localTop = (item.boundingBox.top - windowOffsetY).toFloat()
            val localRight = (item.boundingBox.right - windowOffsetX).toFloat()
            val localBottom = (item.boundingBox.bottom - windowOffsetY).toFloat()

            reusableRectF.set(localLeft, localTop, localRight, localBottom)
            if (reusableRectF.width() < dp(12f) || reusableRectF.height() < dp(10f)) continue

            // 1. Che chữ gốc bằng màu nền trung bình của khung thoại
            comicBoxFillPaint.color = item.backgroundColor
            canvas.drawRoundRect(reusableRectF, cornerRadius, cornerRadius, comicBoxFillPaint)
            canvas.drawRoundRect(reusableRectF, cornerRadius, cornerRadius, comicBoxBorderPaint)

            // 2. Auto-size chữ tiếng Việt nằm trọn trong Rect
            val availWidth = (reusableRectF.width() - innerPad * 2).toInt().coerceAtLeast(12)
            val availHeight = (reusableRectF.height() - innerPad * 2).toInt().coerceAtLeast(10)

            comicTextPaint.color = item.textColor
            val fittedLayout = buildAutoSizedComicLayout(
                text = item.translatedText,
                availWidth = availWidth,
                availHeight = availHeight,
                minTextSizePx = minTextPx,
                maxTextSizePx = maxTextPx
            )

            canvas.save()
            canvas.clipRect(reusableRectF)
            val textX = reusableRectF.left + innerPad
            val extraY = ((availHeight - fittedLayout.height) / 2f).coerceAtLeast(0f)
            val textY = reusableRectF.top + innerPad + extraY
            canvas.translate(textX, textY)
            fittedLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildAutoSizedComicLayout(
        text: String,
        availWidth: Int,
        availHeight: Int,
        minTextSizePx: Float,
        maxTextSizePx: Float
    ): StaticLayout {
        var low = minTextSizePx
        var high = maxTextSizePx
        var bestSize = minTextSizePx
        var bestLayout: StaticLayout? = null

        repeat(7) {
            val mid = (low + high) * 0.5f
            comicTextPaint.textSize = mid
            val candidate = buildStaticLayout(
                text = text,
                paint = comicTextPaint,
                width = availWidth,
                alignment = Layout.Alignment.ALIGN_CENTER,
                lineSpacingMultiplier = 0.96f
            )

            var maxLineW = 0f
            for (i in 0 until candidate.lineCount) {
                maxLineW = max(maxLineW, candidate.getLineWidth(i))
            }

            if (candidate.height <= availHeight && maxLineW <= availWidth + 1f) {
                bestSize = mid
                bestLayout = candidate
                low = mid
            } else {
                high = mid
            }
        }

        if (bestLayout != null) {
            comicTextPaint.textSize = bestSize
            return bestLayout!!
        }

        comicTextPaint.textSize = minTextSizePx
        return buildStaticLayout(
            text = text,
            paint = comicTextPaint,
            width = availWidth,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 0.94f
        )
    }

    private fun drawTransientStatusIfNeeded(canvas: Canvas) {
        val status = transientStatusText ?: return
        val padH = dp(14f).toInt()
        val padV = dp(7f).toInt()
        val maxW = (width - dp(40f).toInt()).coerceAtLeast(dp(120f).toInt())

        val layout = buildStaticLayout(
            text = status,
            paint = statusTextPaint,
            width = maxW - padH * 2,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 1.0f
        )

        var lineW = 0f
        for (i in 0 until layout.lineCount) {
            lineW = max(lineW, layout.getLineWidth(i))
        }

        val pillW = (lineW.toInt() + padH * 2).coerceAtMost(maxW)
        val pillH = layout.height + padV * 2
        val left = (width - pillW) / 2f
        val top = dp(42f)

        reusableRectF.set(left, top, left + pillW, top + pillH)
        canvas.drawRoundRect(reusableRectF, dp(20f), dp(20f), statusBgPaint)

        canvas.save()
        canvas.translate(left + (pillW - (maxW - padH * 2)) / 2f, top + padV)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildStaticLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        alignment: Layout.Alignment,
        lineSpacingMultiplier: Float
    ): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width.coerceAtLeast(16))
            .setAlignment(alignment)
            .setIncludePad(false)
            .setLineSpacing(0f, lineSpacingMultiplier)
            .build()
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    companion object {
        /**
         * Tạo LayoutParams chuẩn cho lớp hiển thị chữ dịch:
         * Bắt buộc bật FLAG_NOT_TOUCHABLE và FLAG_NOT_FOCUSABLE để thao tác chạm/cuộn xuyên 100% qua lớp phủ.
         */
        fun createWindowLayoutParams(): WindowManager.LayoutParams {
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
    }
}
