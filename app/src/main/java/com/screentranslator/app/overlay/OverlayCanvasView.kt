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
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.screentranslator.app.model.TranslatedTextOverlay
import com.screentranslator.app.model.TranslationMode
import kotlin.math.max

/**
 * Lớp phủ vẽ kết quả dịch trực tiếp ĐÈ KHÍT 1:1 LÊN CHỮ GỐC cho cả Video Mode, Audio Mode và Comic Mode:
 * - Cửa sổ phủ toàn bộ màn hình vật lý từ (0, 0) (fitInsetsTypes = 0 + FLAG_LAYOUT_IN_SCREEN + FLAG_LAYOUT_NO_LIMITS)
 *   nên tọa độ pixel khớp tuyệt đối 1:1 với khung hình MediaProjection, không bị lệch theo chiều cao Status Bar.
 * - Cỡ chữ dịch bám sát độ lớn phông chữ gốc (sourceTextSizePx); đoạn văn web dài tự căn lề trái,
 *   tiêu đề & bóng thoại ngắn tự căn giữa.
 * - Bắt buộc bật cờ FLAG_NOT_TOUCHABLE và FLAG_NOT_FOCUSABLE để thao tác chạm/cuộn xuyên 100%.
 */
class OverlayCanvasView(context: Context) : View(context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)

    private var currentMode: TranslationMode = TranslationMode.SUBTITLE
    private var subtitleOverlay: TranslatedTextOverlay? = null
    private var liveAudioSubtitle: String? = null
    private var transientStatusText: String? = null
    private var comicOverlays: List<TranslatedTextOverlay> = emptyList()

    private val windowLocationOnScreen = IntArray(2)
    private val reusableRectF = RectF()

    private val subtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(236, 10, 14, 23)
        style = Paint.Style.FILL
    }

    private val audioSubtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(196, 8, 12, 20)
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

    fun updateSubtitleOverlay(overlay: TranslatedTextOverlay?) {
        if (subtitleOverlay != overlay) {
            subtitleOverlay = overlay
            postInvalidateOnAnimation()
        }
    }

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

        // Kiểm tra xem Canvas có đang phủ toàn màn hình vật lý (0,0 -> realW,realH) hay không.
        // Trên một số ROM (ColorOS/HyperOS), getLocationOnScreen() báo sai offsetY = statusBarHeight
        // dù cửa sổ FLAG_LAYOUT_IN_SCREEN đã vẽ từ đỉnh y = 0 -> dẫn tới lệch lên trên ~90px.
        val (realW, realH) = queryRealScreenSize()
        val coversFullPhysicalScreen = width >= realW - 4 && height >= realH - 4

        val offsetX: Int
        val offsetY: Int
        if (coversFullPhysicalScreen) {
            offsetX = 0
            offsetY = 0
        } else {
            getLocationOnScreen(windowLocationOnScreen)
            offsetX = windowLocationOnScreen[0]
            offsetY = windowLocationOnScreen[1]
        }

        when (currentMode) {
            TranslationMode.SUBTITLE -> drawSubtitleInPlaceOverSource(canvas, offsetX, offsetY)
            TranslationMode.AUDIO -> drawLiveAudioMovieSubtitle(canvas)
            TranslationMode.COMIC -> drawComicInPlaceOverSource(canvas, offsetX, offsetY)
        }

        drawTransientStatusIfNeeded(canvas)
    }

    private fun drawLiveAudioMovieSubtitle(canvas: Canvas) {
        val raw = liveAudioSubtitle ?: return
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

        val targetSizePx = item.sourceTextSizePx
            .takeIf { it > 0f }
            ?.coerceIn(sp(11f), sp(32f))
            ?: sp(15f)

        val padH = dp(8f)
        val padV = dp(4f)
        val screenMargin = dp(12f)
        val maxAllowedBoxWidth = (width - screenMargin * 2).coerceAtLeast(dp(120f))

        subtitleTextPaint.textSize = targetSizePx
        val singleLineMeasuredW = subtitleTextPaint.measureText(text)
        val desiredTextW = max(origWidth, singleLineMeasuredW).coerceAtMost(maxAllowedBoxWidth - padH * 2)

        val layout = fitTextAtSourceSize(
            text = text,
            paint = subtitleTextPaint,
            availWidth = desiredTextW.toInt().coerceAtLeast(24),
            maxHeight = (origHeight * 2.1f + dp(12f)).toInt().coerceAtLeast(dp(28f).toInt()),
            targetSizePx = targetSizePx,
            minSizePx = sp(10.5f),
            alignment = Layout.Alignment.ALIGN_CENTER,
            lineSpacingMultiplier = 1.04f
        )

        val maxLineWidth = maxLineWidthOf(layout)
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

    private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val boldTypeface: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    /**
     * Comic & Web Page Mode:
     * - Vẽ hộp nền đục 100% ĐÈ CHÍNH XÁC 1:1 lên tọa độ chữ gốc.
     * - Giữ nguyên kích thước phông chữ gốc (hệ số 1.18x Cap-Height đã chuẩn hóa), cỡ tối thiểu 12sp rõ nét.
     * - Cho phép hộp tiêu đề ngắn mở rộng nhẹ chiều ngang (+25%) & chiều dọc (+32%) để tiếng Việt có dấu
     *   giữ nguyên đúng cỡ chữ gốc thay vì bị ép thu nhỏ.
     */
    private fun drawComicInPlaceOverSource(
        canvas: Canvas,
        windowOffsetX: Int,
        windowOffsetY: Int
    ) {
        if (comicOverlays.isEmpty()) return

        val cornerRadius = dp(4f)
        val innerPad = dp(3f)
        val minTextPx = sp(11.5f)
        val screenSidePad = dp(6f)

        for (item in comicOverlays) {
            val localLeft = (item.boundingBox.left - windowOffsetX).toFloat()
            val localTop = (item.boundingBox.top - windowOffsetY).toFloat()
            val localRight = (item.boundingBox.right - windowOffsetX).toFloat()
            val localBottom = (item.boundingBox.bottom - windowOffsetY).toFloat()

            val baseW = localRight - localLeft
            val baseH = localBottom - localTop
            if (baseW < dp(12f) || baseH < dp(10f)) continue

            val targetSizePx = item.sourceTextSizePx
                .takeIf { it > 0f }
                ?.coerceIn(minTextPx, sp(36f))
                ?: sp(15f)

            val isSingleLineHeading = !item.isParagraphLeftAligned && baseH <= targetSizePx * 1.95f
            val alignment = if (item.isParagraphLeftAligned) {
                Layout.Alignment.ALIGN_NORMAL
            } else {
                Layout.Alignment.ALIGN_CENTER
            }

            comicTextPaint.color = item.textColor
            comicTextPaint.typeface = if (isSingleLineHeading) boldTypeface else mediumTypeface

            val effectiveBoxW = if (isSingleLineHeading) {
                comicTextPaint.textSize = targetSizePx
                val measured = comicTextPaint.measureText(item.translatedText) + innerPad * 2 + dp(6f)
                val maxExpandedW = (baseW * 1.25f).coerceAtMost(width - screenSidePad * 2)
                max(baseW, measured.coerceAtMost(maxExpandedW))
            } else {
                baseW
            }

            val availWidth = (effectiveBoxW - innerPad * 2).toInt().coerceAtLeast(18)
            val maxFitHeight = if (item.isParagraphLeftAligned) {
                (baseH * 1.22f + dp(8f)).toInt()
            } else {
                (baseH * 1.32f + dp(8f)).toInt()
            }.coerceAtLeast(dp(20f).toInt())

            val fittedLayout = fitTextAtSourceSize(
                text = item.translatedText,
                paint = comicTextPaint,
                availWidth = availWidth,
                maxHeight = maxFitHeight,
                targetSizePx = targetSizePx,
                minSizePx = minTextPx,
                alignment = alignment,
                lineSpacingMultiplier = if (item.isParagraphLeftAligned) 1.08f else 1.0f
            )

            val drawW = max(baseW, effectiveBoxW)
            val drawH = max(baseH, fittedLayout.height + innerPad * 2)

            val drawLeft = if (item.isParagraphLeftAligned) {
                localLeft.coerceIn(screenSidePad, max(screenSidePad, width - screenSidePad - drawW))
            } else {
                val cx = (localLeft + localRight) * 0.5f
                (cx - drawW * 0.5f).coerceIn(screenSidePad, max(screenSidePad, width - screenSidePad - drawW))
            }
            val drawTop = if (item.isParagraphLeftAligned) {
                localTop
            } else {
                (localTop + localBottom - drawH) * 0.5f
            }

            reusableRectF.set(
                drawLeft.coerceIn(0f, width.toFloat()),
                drawTop.coerceIn(0f, height.toFloat()),
                (drawLeft + drawW).coerceIn(0f, width.toFloat()),
                (drawTop + drawH).coerceIn(0f, height.toFloat())
            )

            // 1. Che sạch 100% chữ gốc bên dưới bằng nền đục trùng màu nền gốc
            comicBoxFillPaint.color = Color.rgb(
                Color.red(item.backgroundColor),
                Color.green(item.backgroundColor),
                Color.blue(item.backgroundColor)
            )
            canvas.drawRoundRect(reusableRectF, cornerRadius, cornerRadius, comicBoxFillPaint)

            // 2. Vẽ chữ tiếng Việt khớp đúng vị trí và bố cục chữ gốc
            canvas.save()
            canvas.clipRect(reusableRectF)
            val textX = reusableRectF.left + innerPad
            val textY = if (item.isParagraphLeftAligned) {
                reusableRectF.top + innerPad
            } else {
                val extraY = ((reusableRectF.height() - innerPad * 2 - fittedLayout.height) * 0.5f).coerceAtLeast(0f)
                reusableRectF.top + innerPad + extraY
            }
            canvas.translate(textX, textY)
            fittedLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun fitTextAtSourceSize(
        text: String,
        paint: TextPaint,
        availWidth: Int,
        maxHeight: Int,
        targetSizePx: Float,
        minSizePx: Float,
        alignment: Layout.Alignment,
        lineSpacingMultiplier: Float
    ): StaticLayout {
        paint.textSize = targetSizePx
        val initialLayout = buildStaticLayout(
            text = text,
            paint = paint,
            width = availWidth,
            alignment = alignment,
            lineSpacingMultiplier = lineSpacingMultiplier
        )
        if (initialLayout.height <= maxHeight && maxLineWidthOf(initialLayout) <= availWidth + 1.5f) {
            return initialLayout
        }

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
                alignment = alignment,
                lineSpacingMultiplier = lineSpacingMultiplier
            )
            if (candidate.height <= maxHeight && maxLineWidthOf(candidate) <= availWidth + 1.5f) {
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
            alignment = alignment,
            lineSpacingMultiplier = 0.94f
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
        val top = dp(48f)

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

    private fun queryRealScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    companion object {
        /**
         * Tạo LayoutParams phủ kín 100% màn hình vật lý (từ pixel 0,0 tới đáy màn hình,
         * tắt fitInsetsTypes trên Android 11+) và bật FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE
         * để tọa độ đè khít 1:1 với chữ gốc mà vẫn chạm/cuộn xuyên qua hoàn toàn.
         */
        fun createWindowLayoutParams(): WindowManager.LayoutParams {
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }
        }
    }
}
