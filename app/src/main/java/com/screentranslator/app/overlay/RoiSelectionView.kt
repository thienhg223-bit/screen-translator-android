package com.screentranslator.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.max

/**
 * Khung chữ nhật chọn vùng phụ đề (ROI - Region of Interest) cho Chế độ Video (Subtitle Mode):
 * - Có thể kéo thả tự do (chạm bên trong khung) và thay đổi kích thước mượt mà (kéo ở 4 góc khung).
 * - Hỗ trợ chế độ Khóa khung (isLocked = true -> gắn cờ FLAG_NOT_TOUCHABLE để chạm xuyên qua cả khung ROI).
 * - Tính toán tọa độ cắt bên trong viền (getInnerCropScreenRect) nên không bao giờ chụp dính nét vẽ khung ROI.
 */
class RoiSelectionView(
    context: Context,
    private val windowManager: WindowManager,
    private val onRoiChanged: (Rect) -> Unit
) : View(context) {

    private var layoutParamsRef: WindowManager.LayoutParams? = null
    private var isLocked: Boolean = false

    private enum class TouchAction {
        NONE,
        DRAG,
        RESIZE_TOP_LEFT,
        RESIZE_TOP_RIGHT,
        RESIZE_BOTTOM_LEFT,
        RESIZE_BOTTOM_RIGHT
    }

    private var activeAction: TouchAction = TouchAction.NONE
    private var downRawX = 0f
    private var downRawY = 0f
    private var initialX = 0
    private var initialY = 0
    private var initialWidth = 0
    private var initialHeight = 0

    private val locationBuffer = IntArray(2)
    private val outerRectF = RectF()
    private val badgeRectF = RectF()

    private val minRoiWidthPx = dp(150f).toInt()
    private val minRoiHeightPx = dp(52f).toInt()
    private val cornerHitZonePx = dp(28f)
    private val borderInsetPx = dp(5f).toInt()
    private val topBadgeHeightPx = dp(20f)

    private val unlockedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(18, 56, 189, 248)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(5f)), 0f)
    }

    private val lockedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }

    private val cornerHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        strokeCap = Paint.Cap.ROUND
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(186, 230, 253)
        textSize = sp(10.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun bindLayoutParams(params: WindowManager.LayoutParams) {
        layoutParamsRef = params
    }

    fun setLocked(locked: Boolean) {
        if (isLocked == locked) return
        isLocked = locked
        val params = layoutParamsRef
        if (params != null && isAttachedToWindow) {
            params.flags = if (locked) {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            runCatching { windowManager.updateViewLayout(this, params) }
        }
        invalidate()
    }

    /**
     * Trả về tọa độ vùng lõi bên trong khung ROI theo hệ tọa độ màn hình vật lý (đã bù trừ Status/Nav Bar),
     * loại bỏ hoàn toàn đường viền và nhãn tiêu đề của khung ROI để OCR chỉ đọc sạch chữ phụ đề video.
     */
    fun getInnerCropScreenRect(): Rect {
        getLocationOnScreen(locationBuffer)
        val screenLeft = locationBuffer[0]
        val screenTop = locationBuffer[1]

        val topExtraInset = if (isLocked) borderInsetPx else (topBadgeHeightPx.toInt() + borderInsetPx)
        val left = screenLeft + borderInsetPx
        val top = screenTop + topExtraInset
        val right = max(left + 16, screenLeft + width - borderInsetPx)
        val bottom = max(top + 16, screenTop + height - borderInsetPx)

        return Rect(left, top, right, bottom)
    }

    /**
     * Trả về toàn bộ khung bao bên ngoài của ROI trên màn hình để thanh phụ đề tránh đè lên.
     */
    fun getOuterScreenRect(): Rect {
        getLocationOnScreen(locationBuffer)
        return Rect(
            locationBuffer[0],
            locationBuffer[1],
            locationBuffer[0] + width,
            locationBuffer[1] + height
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            post { onRoiChanged(getOuterScreenRect()) }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val pad = dp(2f)
        if (isLocked) {
            outerRectF.set(pad, pad, width - pad, height - pad)
            canvas.drawRoundRect(outerRectF, dp(8f), dp(8f), lockedBorderPaint)
            return
        }

        // Khi mở khóa: hiển thị thanh nhãn nhỏ phía trên + khung nét đứt + 4 tay nắm góc để kéo giãn
        val frameTop = topBadgeHeightPx
        outerRectF.set(pad, frameTop, width - pad, height - pad)
        canvas.drawRoundRect(outerRectF, dp(8f), dp(8f), unlockedFillPaint)
        canvas.drawRoundRect(outerRectF, dp(8f), dp(8f), borderPaint)

        // Vẽ 4 tay nắm chữ L ở 4 góc để người dùng dễ nhận biết vùng kéo chỉnh kích thước
        val arm = dp(14f)
        val l = outerRectF.left
        val t = outerRectF.top
        val r = outerRectF.right
        val b = outerRectF.bottom

        // Top-Left
        canvas.drawLine(l, t, l + arm, t, cornerHandlePaint)
        canvas.drawLine(l, t, l, t + arm, cornerHandlePaint)
        // Top-Right
        canvas.drawLine(r - arm, t, r, t, cornerHandlePaint)
        canvas.drawLine(r, t, r, t + arm, cornerHandlePaint)
        // Bottom-Left
        canvas.drawLine(l, b - arm, l, b, cornerHandlePaint)
        canvas.drawLine(l, b, l + arm, b, cornerHandlePaint)
        // Bottom-Right
        canvas.drawLine(r - arm, b, r, b, cornerHandlePaint)
        canvas.drawLine(r, b - arm, r, b, cornerHandlePaint)

        // Nhãn hướng dẫn nằm bên ngoài vùng cắt OCR (ở dải topBadgeHeightPx)
        val label = "ROI Phụ đề • Kéo để di chuyển / Kéo góc để co giãn"
        val textW = badgeTextPaint.measureText(label)
        val badgeW = (textW + dp(16f)).coerceAtMost(width - dp(8f))
        badgeRectF.set(pad, 0f, pad + badgeW, topBadgeHeightPx - dp(2f))
        canvas.drawRoundRect(badgeRectF, dp(6f), dp(6f), badgeBgPaint)

        val fm = badgeTextPaint.fontMetrics
        val baseline = badgeRectF.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.save()
        canvas.clipRect(badgeRectF)
        canvas.drawText(label, badgeRectF.left + dp(8f), baseline, badgeTextPaint)
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isLocked) return false
        val params = layoutParamsRef ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                initialX = params.x
                initialY = params.y
                initialWidth = params.width
                initialHeight = params.height
                activeAction = detectTouchZone(event.x, event.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeAction == TouchAction.NONE) return false
                val dx = (event.rawX - downRawX).toInt()
                val dy = (event.rawY - downRawY).toInt()
                val screenSize = queryUsableScreenSize()
                val maxW = screenSize.first
                val maxH = screenSize.second

                when (activeAction) {
                    TouchAction.DRAG -> {
                        params.x = (initialX + dx).coerceIn(0, max(0, maxW - params.width))
                        params.y = (initialY + dy).coerceIn(0, max(0, maxH - params.height))
                    }
                    TouchAction.RESIZE_BOTTOM_RIGHT -> {
                        params.width = (initialWidth + dx).coerceIn(minRoiWidthPx, maxW - initialX)
                        params.height = (initialHeight + dy).coerceIn(minRoiHeightPx, maxH - initialY)
                    }
                    TouchAction.RESIZE_BOTTOM_LEFT -> {
                        val newLeft = (initialX + dx).coerceIn(0, initialX + initialWidth - minRoiWidthPx)
                        params.width = (initialWidth - (newLeft - initialX)).coerceAtLeast(minRoiWidthPx)
                        params.x = newLeft
                        params.height = (initialHeight + dy).coerceIn(minRoiHeightPx, maxH - initialY)
                    }
                    TouchAction.RESIZE_TOP_RIGHT -> {
                        val newTop = (initialY + dy).coerceIn(0, initialY + initialHeight - minRoiHeightPx)
                        params.height = (initialHeight - (newTop - initialY)).coerceAtLeast(minRoiHeightPx)
                        params.y = newTop
                        params.width = (initialWidth + dx).coerceIn(minRoiWidthPx, maxW - initialX)
                    }
                    TouchAction.RESIZE_TOP_LEFT -> {
                        val newLeft = (initialX + dx).coerceIn(0, initialX + initialWidth - minRoiWidthPx)
                        val newTop = (initialY + dy).coerceIn(0, initialY + initialHeight - minRoiHeightPx)
                        params.width = (initialWidth - (newLeft - initialX)).coerceAtLeast(minRoiWidthPx)
                        params.height = (initialHeight - (newTop - initialY)).coerceAtLeast(minRoiHeightPx)
                        params.x = newLeft
                        params.y = newTop
                    }
                    TouchAction.NONE -> Unit
                }

                if (isAttachedToWindow) {
                    runCatching { windowManager.updateViewLayout(this, params) }
                    onRoiChanged(getOuterScreenRect())
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeAction = TouchAction.NONE
                onRoiChanged(getOuterScreenRect())
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun detectTouchZone(localX: Float, localY: Float): TouchAction {
        val nearLeft = localX <= cornerHitZonePx
        val nearRight = localX >= width - cornerHitZonePx
        val nearTop = localY <= cornerHitZonePx + topBadgeHeightPx * 0.5f
        val nearBottom = localY >= height - cornerHitZonePx

        return when {
            nearBottom && nearRight -> TouchAction.RESIZE_BOTTOM_RIGHT
            nearBottom && nearLeft -> TouchAction.RESIZE_BOTTOM_LEFT
            nearTop && nearRight -> TouchAction.RESIZE_TOP_RIGHT
            nearTop && nearLeft -> TouchAction.RESIZE_TOP_LEFT
            else -> TouchAction.DRAG
        }
    }

    private fun queryUsableScreenSize(): Pair<Int, Int> {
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
        fun createInitialLayoutParams(context: Context, wm: WindowManager): WindowManager.LayoutParams {
            val dm = context.resources.displayMetrics
            val (screenW, screenH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                dm.widthPixels to dm.heightPixels
            }

            val initWidth = (screenW * 0.86f).toInt().coerceAtLeast(320)
            val initHeight = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                115f,
                dm
            ).toInt()
            val initX = ((screenW - initWidth) / 2).coerceAtLeast(0)
            val initY = (screenH * 0.62f).toInt().coerceAtLeast(0)

            return WindowManager.LayoutParams(
                initWidth,
                initHeight,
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
