package com.screentranslator.app.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Quản lý trích xuất khung hình màn hình qua MediaProjection + VirtualDisplay + ImageReader.
 *
 * Tuân thủ nghiêm ngặt Android 14+ (API 34+):
 * 1. Chỉ khởi tạo SAU KHI ScreenTranslateService đã gọi startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION).
 * 2. BẮT BUỘC đăng ký MediaProjection.Callback TRƯỚC KHI gọi createVirtualDisplay().
 * 3. Tự động đồng bộ lại kích thước ImageReader/VirtualDisplay khi xoay ngang/dọc màn hình (xem video full-screen).
 * 4. Giải phóng triệt để Image.close() và Bitmap.recycle() để không bao giờ bị tràn RAM (OOM).
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onProjectionStopped: () -> Unit
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val projectionManager = context.getSystemService(MediaProjectionManager::class.java)

    private val captureMutex = Mutex()

    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentDensityDpi: Int = DisplayMetrics.DENSITY_HIGH

    // Giữ tối đa 1 khung hình gần nhất cho trường hợp màn hình đứng yên (SurfaceFlinger không đẩy frame mới),
    // khung cũ luôn được recycle() ngay lập tức khi có frame mới hoặc khi dừng Service.
    private var latestCachedFrame: Bitmap? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection đã bị dừng bởi hệ thống hoặc người dùng.")
            releaseInternal(stopProjection = false)
            onProjectionStopped()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0 && (width != currentWidth || height != currentHeight)) {
                Log.i(TAG, "Kích thước nội dung quay thay đổi: ${width}x${height}")
                reconfigureVirtualDisplaySize(width, height)
            }
        }
    }

    /**
     * Khởi tạo phiên chụp màn hình từ token MediaProjection.
     * Lưu ý: ForegroundService PHẢI được startForeground trước khi gọi hàm này.
     */
    fun start(resultCode: Int, resultData: Intent): Boolean {
        return try {
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread
            backgroundHandler = handler

            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                Log.e(TAG, "getMediaProjection trả về null")
                release()
                return false
            }
            mediaProjection = projection

            // BẮT BUỘC TRÊN ANDROID 14+ (API 34+):
            // Phải gọi registerCallback TRƯỚC createVirtualDisplay, nếu không sẽ văng IllegalStateException!
            projection.registerCallback(projectionCallback, handler)

            val metrics = queryRealScreenMetrics()
            currentWidth = metrics.widthPixels
            currentHeight = metrics.heightPixels
            currentDensityDpi = metrics.densityDpi

            val reader = ImageReader.newInstance(
                currentWidth,
                currentHeight,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                currentWidth,
                currentHeight,
                currentDensityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Lỗi khi khởi tạo ScreenCaptureManager", t)
            release()
            false
        }
    }

    /**
     * Cung cấp đối tượng MediaProjection đang hoạt động cho AudioPlaybackCapture (Chế độ Nghe phim).
     */
    fun getMediaProjection(): MediaProjection? = mediaProjection

    /**
     * Chụp toàn màn hình (dùng cho Comic Mode).
     * Trả về một bản copy Bitmap độc lập để caller tự gọi recycle() sau khi OCR & lấy màu nền xong.
     */
    suspend fun captureFullScreenBitmap(): Bitmap? = withContext(Dispatchers.Default) {
        captureMutex.withLock {
            ensureScreenDimensionsSynced()
            val frame = acquireOrReuseLatestFrameLocked() ?: return@withLock null
            if (frame.isRecycled) return@withLock null
            runCatching {
                frame.copy(Bitmap.Config.ARGB_8888, false)
            }.getOrNull()
        }
    }

    /**
     * Chụp và cắt chính xác vùng ROI cho Video Mode.
     *
     * @param roiRect Tọa độ vùng ROI.
     * @param isScreenCoordinates Nếu true: roiRect đã lấy qua View.getLocationOnScreen() (tọa độ vật lý thật).
     *                            Nếu false: roiRect đang tính theo khung cửa sổ (chưa tính độ lệch status/nav bar),
     *                            hàm sẽ tự động bù trừ chính xác độ lệch thanh trạng thái & điều hướng.
     * @return Bitmap vùng ROI mới (caller chịu trách nhiệm gọi bitmap.recycle() sau khi OCR).
     */
    suspend fun captureRoiBitmap(
        roiRect: Rect,
        isScreenCoordinates: Boolean = true
    ): Bitmap? = withContext(Dispatchers.Default) {
        captureMutex.withLock {
            ensureScreenDimensionsSynced()
            val fullFrame = acquireOrReuseLatestFrameLocked() ?: return@withLock null
            if (fullFrame.isRecycled) return@withLock null

            val adjustedRect = mapRoiToBitmapCoordinates(
                roiRect = roiRect,
                isScreenCoordinates = isScreenCoordinates,
                bitmapWidth = fullFrame.width,
                bitmapHeight = fullFrame.height
            )

            if (adjustedRect.width() < MIN_CROP_SIZE_PX || adjustedRect.height() < MIN_CROP_SIZE_PX) {
                return@withLock null
            }

            runCatching {
                Bitmap.createBitmap(
                    fullFrame,
                    adjustedRect.left,
                    adjustedRect.top,
                    adjustedRect.width(),
                    adjustedRect.height()
                )
            }.getOrNull()
        }
    }

    /**
     * Tính toán và bù trừ chính xác độ lệch của Status Bar / Navigation Bar / Display Cutout
     * khi ánh xạ vùng chọn ROI trên lớp phủ sang tọa độ pixel thực của Bitmap chụp màn hình.
     */
    fun mapRoiToBitmapCoordinates(
        roiRect: Rect,
        isScreenCoordinates: Boolean,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): Rect {
        val screenMetrics = queryRealScreenMetrics()
        val systemInsets = querySystemBarInsets()

        // Nếu tọa độ truyền vào là tọa độ trong khung cửa sổ (WindowManager LayoutParams chưa có FLAG_LAYOUT_IN_SCREEN),
        // gốc (0, 0) của cửa sổ nằm dưới Status Bar và bên phải Left Nav Bar -> cộng bù phần inset tương ứng.
        // Ngược lại nếu lấy từ getLocationOnScreen() thì Android đã quy chiếu sẵn về gốc (0, 0) vật lý của màn hình.
        val physicalLeft = if (isScreenCoordinates) roiRect.left else roiRect.left + systemInsets.left
        val physicalTop = if (isScreenCoordinates) roiRect.top else roiRect.top + systemInsets.top
        val physicalRight = if (isScreenCoordinates) roiRect.right else roiRect.right + systemInsets.left
        val physicalBottom = if (isScreenCoordinates) roiRect.bottom else roiRect.bottom + systemInsets.top

        // Đồng bộ tỷ lệ nếu độ phân giải VirtualDisplay khác độ phân giải màn hình vật lý
        val scaleX = if (screenMetrics.widthPixels > 0) {
            bitmapWidth.toFloat() / screenMetrics.widthPixels.toFloat()
        } else 1f
        val scaleY = if (screenMetrics.heightPixels > 0) {
            bitmapHeight.toFloat() / screenMetrics.heightPixels.toFloat()
        } else 1f

        val left = (physicalLeft * scaleX).toInt().coerceIn(0, bitmapWidth)
        val top = (physicalTop * scaleY).toInt().coerceIn(0, bitmapHeight)
        val right = (physicalRight * scaleX).toInt().coerceIn(left, bitmapWidth)
        val bottom = (physicalBottom * scaleY).toInt().coerceIn(top, bitmapHeight)

        return Rect(left, top, right, bottom)
    }

    /**
     * Trả về độ lệch của các thanh hệ thống (Status Bar phía trên, Navigation Bar cạnh trái/phải/dưới).
     */
    fun querySystemBarInsets(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowInsets = windowManager.currentWindowMetrics.windowInsets
            val insets: Insets = windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or
                    WindowInsets.Type.navigationBars() or
                    WindowInsets.Type.displayCutout()
            )
            Rect(insets.left, insets.top, insets.right, insets.bottom)
        } else {
            val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBarHeight = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
            Rect(0, statusBarHeight, 0, 0)
        }
    }

    private suspend fun ensureScreenDimensionsSynced() {
        val metrics = queryRealScreenMetrics()
        if (metrics.widthPixels > 0 &&
            metrics.heightPixels > 0 &&
            (metrics.widthPixels != currentWidth || metrics.heightPixels != currentHeight)
        ) {
            currentDensityDpi = metrics.densityDpi
            reconfigureVirtualDisplaySize(metrics.widthPixels, metrics.heightPixels)
            // Chờ ngắn để VirtualDisplay đẩy frame đầu tiên ở chiều xoay mới
            delay(80)
        }
    }

    private fun reconfigureVirtualDisplaySize(newWidth: Int, newHeight: Int) {
        val vd = virtualDisplay ?: return
        val oldReader = imageReader

        val newReader = ImageReader.newInstance(
            newWidth,
            newHeight,
            PixelFormat.RGBA_8888,
            2
        )

        currentWidth = newWidth
        currentHeight = newHeight
        imageReader = newReader

        runCatching {
            vd.resize(newWidth, newHeight, currentDensityDpi)
            vd.surface = newReader.surface
        }.onFailure { e ->
            Log.e(TAG, "Không thể resize VirtualDisplay", e)
        }

        runCatching { oldReader?.close() }
        recycleCachedFrame()
    }

    private suspend fun acquireOrReuseLatestFrameLocked(): Bitmap? {
        val reader = imageReader ?: return null

        var image: Image? = reader.acquireLatestImage()
        if (image == null && latestCachedFrame == null) {
            // Chờ 1 nhịp VSync ngắn cho lần chụp đầu tiên ngay sau khi tạo VirtualDisplay
            delay(65)
            image = reader.acquireLatestImage()
        }

        if (image != null) {
            val decoded = decodeImageSafely(image)
            if (decoded != null) {
                recycleCachedFrame()
                latestCachedFrame = decoded
            }
        }

        return latestCachedFrame
    }

    /**
     * Trích xuất Bitmap từ android.media.Image và ĐẢM BẢO luôn đóng image.close() + recycle bitmap đệm.
     */
    private fun decodeImageSafely(image: Image): Bitmap? {
        var paddedBitmap: Bitmap? = null
        return try {
            val width = image.width
            val height = image.height
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer ?: return null
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val paddedWidth = width + (rowPadding / pixelStride).coerceAtLeast(0)
            buffer.rewind()

            val temp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            temp.copyPixelsFromBuffer(buffer)

            if (paddedWidth == width) {
                temp
            } else {
                paddedBitmap = temp
                Bitmap.createBitmap(temp, 0, 0, width, height)
            }
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "Thiếu bộ nhớ khi giải mã khung hình", oom)
            recycleCachedFrame()
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Lỗi khi đọc dữ liệu ImageReader", t)
            null
        } finally {
            // Luôn giải phóng bitmap đệm có rowPadding (nếu có) và đóng native buffer của Image
            runCatching {
                if (paddedBitmap != null && !paddedBitmap.isRecycled) {
                    paddedBitmap.recycle()
                }
            }
            runCatching { image.close() }
        }
    }

    private fun queryRealScreenMetrics(): ScreenSizeMetrics {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            val densityDpi = context.resources.configuration.densityDpi
            ScreenSizeMetrics(
                widthPixels = bounds.width(),
                heightPixels = bounds.height(),
                densityDpi = densityDpi
            )
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
            ScreenSizeMetrics(
                widthPixels = dm.widthPixels,
                heightPixels = dm.heightPixels,
                densityDpi = dm.densityDpi
            )
        }
    }

    private fun recycleCachedFrame() {
        val old = latestCachedFrame
        latestCachedFrame = null
        if (old != null && !old.isRecycled) {
            runCatching { old.recycle() }
        }
    }

    fun release() {
        releaseInternal(stopProjection = true)
    }

    private fun releaseInternal(stopProjection: Boolean) {
        val projection = mediaProjection
        mediaProjection = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { imageReader?.close() }
        imageReader = null

        if (projection != null) {
            runCatching { projection.unregisterCallback(projectionCallback) }
            if (stopProjection) {
                runCatching { projection.stop() }
            }
        }

        recycleCachedFrame()

        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        backgroundHandler = null
    }

    private data class ScreenSizeMetrics(
        val widthPixels: Int,
        val heightPixels: Int,
        val densityDpi: Int
    )

    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "ScreenTranslatorVirtualDisplay"
        private const val MIN_CROP_SIZE_PX = 16
    }
}
