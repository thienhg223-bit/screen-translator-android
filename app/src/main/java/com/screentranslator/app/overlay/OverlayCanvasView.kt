package com.screentranslator.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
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
 * Lớp phủ vẽ kết quả dịch trực tiếp ĐÈ LÊN CHỮ GỐC cho cả Video Mode và Comic Mode:
 * - Cỡ chữ dịch bám sát độ lớn phông chữ gốc (sourceTextSizePx), không phóng to lố hay bay nhảy lung tung.
 * - Bắt buộc bật cờ FLAG_NOT_TOUCHABLE và FLAG_NOT_FOCUSABLE để người dùng chạm, cuộn trang web
 *   hoặc bấm Play/Pause video xuyên 100% qua lớp chữ dịch.
 */
class OverlayCanvasView(context: Context) : View(context) {

    private var currentMode: TranslationMode = TranslationMode.SUBTITLE
    private var subtitleOverlay: TranslatedTextOverlay? = null
    private var liveAudioSubtitle: String? = null
    private var transientStatusText: String? = null
    private var comicOverlays: List<TranslatedTextOverlay> = emptyList()

    private val windowLocationOnScreen = IntArray(2)
    private val reusableRectF = RectF()

    private val subtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 10, 14, 23) // Nền tối mờ che sạch phụ đề gốc bên dưới
        style = Paint.Style.FILL
    }

    private val audioSubtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(196, 8, 12, 20) // Nền phụ đề phim điện ảnh dịu mắt
        style = Paint.Style.FILL
    }

    private val subtitleTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setShadowLayer(dp(1.5f), 0f, dp(0.8f), Color.BLACK)
    }

    private val comicBoxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val comicTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val statusTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
        textSize = sp(12f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun setMode(mode: TranslationMode) {
        if (currentMode != mode) {
            currentMode = mode
            if (mode != TranslationMode.COMIC) comicOverlays = emptyList()
            if (mode != TranslationMode.SUBTITLE) subtitleOverlay = null
            if (mode != TranslationMode.AUDIO) liveAudioSubtitle = null
            postInvalidateOnAnimation()
        }
    }

    /**
     * Cập nhật phụ đề Video Mode kèm đúng khung tọa độ & cỡ phông chữ gốc để vẽ đè trực tiếp lên chữ gốc.
     */
    fun updateSubtitleOverlay(overlay: TranslatedTextOverlay?) {
        if (subtitleOverlay != overlay) {
            subtitleOverlay = overlay
            postInvalidateOnAnimation()
        }
    }

    /**
     * Cập nhật câu phụ đề dịch trực tiếp từ giọng nói trong phim (Chế độ Nghe phim).
     */
    fun updateAudioSubtitle(translatedText: String?) {
        val cleaned = translatedText?.trim()?.takeIf { it.isNotEmpty() }
        if (liveAudioSubtitle != cleaned) {
            liveAudioSubtitle = cleaned
            postInvalidateOnAnimation()
        }
    }

    fun hasActiveSubtitle(): Boolean = subtitleOverlay != null

    fun showComicOverlays(overlays: List<TranslatedTextOverlay>) {
        comicOverlays = overlays
        postInvalidateOnAnimation()
    }

    fun clearAllOverlays() {
        subtitleOverlay = null
        liveAudioSubtitle = null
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

        // Xác định độ lệch thực tế của cửa sổ lớp phủ so với gốc (0, 0) màn hình vật lý
        getLocationOnScreen(windowLocationOnScreen)
        val offsetX = windowLocationOnScreen[0]
        val offsetY = windowLocationOnScreen[1]

        when (currentMode) {
            TranslationMode.SUBTITLE -> drawSubtitleInPlaceOverSource(canvas, offsetX, offsetY)
            TranslationMode.AUDIO -> drawLiveAudioMovieSubtitle(canvas)
            TranslationMode.COMIC -> drawComicInPlaceOverSource(canvas, offsetX, offsetY)
        }

        drawTransientStatusIfNeeded(canvas)
    }

    /**
     * Audio Mode (Nghe phim): Vẽ thanh phụ đề điện ảnh cố định ở cạnh dưới màn hình,
     * tự thích ứng màn hình ngang/dọc, hiển thị tối đa 3 dòng gần nhất để không che mặt diễn viên.
     */
    private fun drawLiveAudioMovieSubtitle(canvas: Canvas) {
        val raw = liveAudioSubtitle ?: return
        // Nếu câu thoại quá dài, giữ ~140 ký tự cuối cùng (phần diễn viên đang nói hiện tại)
        val text = if (raw.length > 140) "…" + raw.takeLast(138).trimStart() else raw

        val isLandscape = width > height
        val sideMargin = if (isLandscape) (width * 0.12f).toInt() else dp(16f).toInt()
        val bottomMargin = if (isLandscape) dp(24f) else dp(64f)
        val padH = dp(14f).toInt()
        val padV = dp(8f).toInt()

        val maxBarW = (width - sideMargin * 2).coerceAtLeast(dp(160f).toInt())
        val maxTextW = (maxBarW - padH * 2).coerceAtLeast(dp(120f).toInt())

        subtitleTextPaint.textSize = if (isLandscape) sp(17f) else sp(15.5f)
        val layout = buildStaticLayout(
            text = text,
            paint = subtitleTextPaint,
            width = maxTextW,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 1.08f
        )

        val lineW = maxLineWidthOf(layout)
        val barW = (lineW + padH * 2).coerceAtMost(maxBarW.toFloat())
        val barH = (layout.height + padV * 2).toFloat()

        val left = (width - barW) * 0.5f
        val top = (height - bottomMargin - barH).coerceAtLeast(dp(20f))

        reusableRectF.set(left, top, left + barW, top + barH)
        canvas.drawRoundRect(reusableRectF, dp(10f), dp(10f), audioSubtitleBgPaint)

        canvas.save()
        canvas.translate(left + (barW - layout.width) * 0.5f, top + padV)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Video Mode: Vẽ chữ phụ đề sau dịch ĐÈ TRỰC TIẾP LÊN ĐÚNG TỌA ĐỘ CHỮ GỐC
     * với độ lớn phông chữ bằng đúng phông chữ gốc (không nhảy lên/xuống lung tung).
     */
    private fun drawSubtitleInPlaceOverSource(
        canvas: Canvas,
        windowOffsetX: Int,
        windowOffsetY: Int
    ) {
        val item = subtitleOverlay ?: return
        val text = item.translatedText.trim()
        if (text.isEmpty()) return

        val origLeft = (item.boundingBox.left - windowOffsetX).toFloat()
        val origTop = (item.boundingBox.top - windowOffsetY).toFloat()
        val origRight = (item.boundingBox.right - windowOffsetX).toFloat()
        val origBottom = (item.boundingBox.bottom - windowOffsetY).toFloat()
        val origWidth = (origRight - origLeft).coerceAtLeast(dp(40f))
        val origHeight = (origBottom - origTop).coerceAtLeast(dp(18f))

        // Cỡ chữ mục tiêu = đúng cỡ chữ gốc đo từ OCR (giới hạn an toàn trong 11sp..28sp)
        val targetSizePx = item.sourceTextSizePx
            .takeIf { it > 0f }
            ?.coerceIn(sp(11f), sp(28f))
            ?: sp(15f)

        val padH = dp(8f)
        val padV = dp(4f)
        val screenMargin = dp(12f)
        val maxAllowedBoxWidth = (width - screenMargin * 2).coerceAtLeast(dp(120f))

        // Ưu tiên chiều rộng đủ chứa bản dịch tiếng Việt ở đúng cỡ chữ gốc (tối thiểu bằng đúng chiều rộng chữ gốc để che kín)
        subtitleTextPaint.textSize = targetSizePx
        val singleLineMeasuredW = subtitleTextPaint.measureText(text)
        val desiredTextW = max(origWidth, singleLineMeasuredW).coerceAtMost(maxAllowedBoxWidth - padH * 2)

        val layout = fitTextAtSourceSize(
            text = text,
            paint = subtitleTextPaint,
            availWidth = desiredTextW.toInt().coerceAtLeast(24),
            maxHeight = (origHeight * 1.95f + dp(12f)).toInt().coerceAtLeast(dp(28f).toInt()),
            targetSizePx = targetSizePx,
            minSizePx = sp(10.5f),
            lineSpacingMultiplier = 1.04f
        )

        var maxLineWidth = 0f
        for (i in 0 until layout.lineCount) {
            maxLineWidth = max(maxLineWidth, layout.getLineWidth(i))
        }

        // Hộp che nền tối ôm khít chữ gốc (ít nhất che kín toàn bộ chữ gốc bên dưới)
        val boxW = max(origWidth + padH * 2, maxLineWidth + padH * 2).coerceAtMost(maxAllowedBoxWidth)
        val boxH = max(origHeight + padV * 2, layout.height + padV * 2)

        val centerX = (origLeft + origRight) * 0.5f
        val centerY = (origTop + origBottom) * 0.5f

        val boxLeft = (centerX - boxW * 0.5f).coerceIn(screenMargin, max(screenMargin, width - screenMargin - boxW))
        val boxTop = (centerY - boxH * 0.5f).coerceIn(dp(8f), max(dp(8f), height - dp(8f) - boxH))

        reusableRectF.set(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
        canvas.drawRoundRect(reusableRectF, dp(6f), dp(6f), subtitleBgPaint)

        canvas.save()
        val textX = boxLeft + (boxW - layout.width) * 0.5f
        val textY = boxTop + (boxH - layout.height) * 0.5f
        canvas.translate(textX, textY)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Comic Mode: Vẽ đè khít lên từng Rect chữ gốc với nền cùng màu viền bóng thoại
     * và cỡ chữ bằng đúng độ lớn phông chữ gốc (chỉ thu nhỏ vừa đủ nếu câu tiếng Việt dài hơn khung,
     * KHÔNG phóng to lố hơn chữ gốc).
     */
    private fun drawComicInPlaceOverSource(
        canvas: Canvas,
        windowOffsetX: Int,
        windowOffsetY: Int
    ) {
        if (comicOverlays.isEmpty()) return

        val cornerRadius = dp(4f)
        val innerPad = dp(2f)
        val minTextPx = sp(8f)

        for (item in comicOverlays) {
            val localLeft = (item.boundingBox.left - windowOffsetX).toFloat()
            val localTop = (item.boundingBox.top - windowOffsetY).toFloat()
            val localRight = (item.boundingBox.right - windowOffsetX).toFloat()
            val localBottom = (item.boundingBox.bottom - windowOffsetY).toFloat()

            reusableRectF.set(localLeft, localTop, localRight, localBottom)
            if (reusableRectF.width() < dp(12f) || reusableRectF.height() < dp(10f)) continue

            // 1. Che sạch chữ gốc bằng đúng màu nền của bóng thoại
            comicBoxFillPaint.color = item.backgroundColor
            canvas.drawRoundRect(reusableRectF, cornerRadius, cornerRadius, comicBoxFillPaint)

            // 2. Vẽ chữ tiếng Việt với cỡ chữ bám sát cỡ chữ gốc (sourceTextSizePx)
            val availWidth = (reusableRectF.width() - innerPad * 2).toInt().coerceAtLeast(14)
            val availHeight = (reusableRectF.height() - innerPad * 2).toInt().coerceAtLeast(12)

            val targetSizePx = item.sourceTextSizePx
                .takeIf { it > 0f }
                ?.coerceIn(minTextPx, sp(24f))
                ?: sp(13f)

            comicTextPaint.color = item.textColor
            val fittedLayout = fitTextAtSourceSize(
                text = item.translatedText,
                paint = comicTextPaint,
                availWidth = availWidth,
                maxHeight = availHeight,
                targetSizePx = targetSizePx,
                minSizePx = minTextPx,
                lineSpacingMultiplier = 0.96f
            )

            canvas.save()
            canvas.clipRect(reusableRectF)
            val textX = reusableRectF.left + innerPad
            val extraY = ((availHeight - fittedLayout.height) * 0.5f).coerceAtLeast(0f)
            val textY = reusableRectF.top + innerPad + extraY
            canvas.translate(textX, textY)
            fittedLayout.draw(canvas)
            canvas.restore()
        }
    }

    /**
     * Ưu tiên giữ nguyên độ lớn phông chữ gốc (targetSizePx).
     * Chỉ thu nhỏ dần khi văn bản dịch quá dài vượt quá khung chứa, tuyệt đối không phóng to vượt quá chữ gốc.
     */
    private fun fitTextAtSourceSize(
        text: String,
        paint: TextPaint,
        availWidth: Int,
        maxHeight: Int,
        targetSizePx: Float,
        minSizePx: Float,
        lineSpacingMultiplier: Float
    ): StaticLayout {
        // Thử ngay cỡ chữ gốc trước (nhanh nhất & giữ đúng 100% cỡ chữ gốc khi vừa khung)
        paint.textSize = targetSizePx
        val initialLayout = buildStaticLayout(
            text = text,
            paint = paint,
            width = availWidth,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = lineSpacingMultiplier
        )
        if (initialLayout.height <= maxHeight && maxLineWidthOf(initialLayout) <= availWidth + 1f) {
            return initialLayout
        }

        // Nếu bản dịch dài hơn hộp chữ gốc -> tìm kiếm nhị phân từ minSizePx đến targetSizePx để vừa khít
        var low = minSizePx
        var high = targetSizePx
        var bestLayout: StaticLayout? = null

        repeat(6) {
            val mid = (low + high) * 0.5f
            paint.textSize = mid
            val candidate = buildStaticLayout(
                text = text,
                paint = paint,
                width = availWidth,
                alignment = Layout.Alignment.ALIGN_CENTER,
                lineSpacingMultiplier = lineSpacingMultiplier
            )
            if (candidate.height <= maxHeight && maxLineWidthOf(candidate) <= availWidth + 1f) {
                bestLayout = candidate
                low = mid
            } else {
                high = mid
            }
        }

        if (bestLayout != null) return bestLayout!!

        paint.textSize = minSizePx
        return buildStaticLayout(
            text = text,
            paint = paint,
            width = availWidth,
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 0.92f
        )
    }

    private fun maxLineWidthOf(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            maxW = max(maxW, layout.getLineWidth(i))
        }
        return maxW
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

        val lineW = maxLineWidthOf(layout)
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
