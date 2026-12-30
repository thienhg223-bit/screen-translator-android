package com.screentranslator.app.ocr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.screentranslator.app.model.OcrScript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Một khung thoại truyện tranh đã được gom nhóm từ các dòng/khối chữ liền kề kèm màu nền viền.
 */
data class ComicTextCluster(
    val combinedText: String,
    val boundingBox: Rect,
    val backgroundColor: Int,
    val textColor: Int
)

/**
 * Bộ xử lý nhận diện chữ viết (OCR) dựa trên Google ML Kit Text Recognition v2:
 * - Tự động chuyển đổi nóng (hot-swap) giữa 4 bộ recognizer (LATIN, JAPANESE, KOREAN, CHINESE)
 *   ngay khi người dùng đổi ngôn ngữ nguồn trong lúc Service đang chạy.
 * - Tích hợp thuật toán gom nhóm không gian (Spatial Connected-Components) cho khung thoại truyện tranh,
 *   hỗ trợ cả chữ ngang (Manhwa/Webtoon/Comic) lẫn chữ dọc phải-sang-trái (Manga Nhật/Manhua Trung).
 * - Lấy mẫu màu trung bình từ viền của Rect để che nền chữ gốc tự nhiên.
 */
class OcrProcessor {

    private val recognizerMutex = Mutex()
    private var activeScript: OcrScript? = null
    private var activeRecognizer: TextRecognizer? = null

    /**
     * Nhận diện văn bản trong vùng ROI đã cắt cho Video Mode (Subtitle Mode).
     */
    suspend fun recognizeSubtitle(
        roiBitmap: Bitmap,
        script: OcrScript
    ): String = withContext(Dispatchers.Default) {
        if (roiBitmap.isRecycled) return@withContext ""

        val visionText = runRecognitionSafely(roiBitmap, script) ?: return@withContext ""

        // Sắp xếp các dòng theo thứ tự từ trên xuống dưới, từ trái sang phải
        val sortedLines = visionText.textBlocks
            .flatMap { it.lines }
            .filter { it.text.isNotBlank() && it.boundingBox != null }
            .sortedWith(
                compareBy<Text.Line> { (it.boundingBox?.centerY() ?: 0) / 14 }
                    .thenBy { it.boundingBox?.left ?: 0 }
            )

        val separator = if (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) "" else " "
        sortedLines
            .joinToString(separator = separator) { it.text.trim() }
            .trim()
    }

    /**
     * Quét toàn màn hình cho Comic Mode, loại bỏ vùng thanh trạng thái/điều hướng hệ thống,
     * gom nhóm các khối chữ cùng khung thoại và lấy màu nền trung bình từ viền Rect.
     */
    suspend fun recognizeAndGroupComicPage(
        fullScreenBitmap: Bitmap,
        script: OcrScript,
        topSystemInsetPx: Int = 0,
        bottomSystemInsetPx: Int = 0
    ): List<ComicTextCluster> = withContext(Dispatchers.Default) {
        if (fullScreenBitmap.isRecycled) return@withContext emptyList()

        val visionText = runRecognitionSafely(fullScreenBitmap, script) ?: return@withContext emptyList()

        val bmpWidth = fullScreenBitmap.width
        val bmpHeight = fullScreenBitmap.height
        val safeTop = topSystemInsetPx.coerceAtLeast(0)
        val safeBottom = (bmpHeight - bottomSystemInsetPx.coerceAtLeast(0)).coerceAtLeast(safeTop + 1)

        // Thu thập các đơn vị dòng (Line) hợp lệ nằm trong vùng hiển thị nội dung truyện
        val rawUnits = mutableListOf<AtomicTextUnit>()
        for (block in visionText.textBlocks) {
            val lines = block.lines
            if (lines.isNotEmpty()) {
                for (line in lines) {
                    val box = line.boundingBox ?: continue
                    val clean = line.text.trim()
                    if (!isValidComicTextUnit(clean, box, safeTop, safeBottom, bmpWidth, bmpHeight)) continue
                    rawUnits.add(AtomicTextUnit(clean, Rect(box)))
                }
            } else {
                val box = block.boundingBox ?: continue
                val clean = block.text.trim()
                if (!isValidComicTextUnit(clean, box, safeTop, safeBottom, bmpWidth, bmpHeight)) continue
                rawUnits.add(AtomicTextUnit(clean, Rect(box)))
            }
        }

        if (rawUnits.isEmpty()) return@withContext emptyList()

        // Gom nhóm các dòng gần nhau trong cùng một khung thoại (Union-Find Connected Components)
        val groupedUnits = groupUnitsIntoBubbles(rawUnits, script)

        groupedUnits.mapNotNull { group ->
            val combinedText = mergeBubbleLinesInReadingOrder(group, script)
            if (combinedText.isBlank()) return@mapNotNull null

            val unionRect = computeUnionRect(group, bmpWidth, bmpHeight)
            val bgColor = sampleBorderBackgroundColor(fullScreenBitmap, unionRect)
            val fgColor = pickContrastingTextColor(bgColor)

            ComicTextCluster(
                combinedText = combinedText,
                boundingBox = unionRect,
                backgroundColor = bgColor,
                textColor = fgColor
            )
        }
    }

    private suspend fun runRecognitionSafely(bitmap: Bitmap, script: OcrScript): Text? {
        return recognizerMutex.withLock {
            try {
                if (bitmap.isRecycled) return@withLock null
                val recognizer = getOrSwitchRecognizerLocked(script)
                val inputImage = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(inputImage).await()
            } catch (t: Throwable) {
                Log.e(TAG, "Lỗi khi chạy ML Kit OCR ($script)", t)
                null
            }
        }
    }

    /**
     * Tự động đóng bộ nhận diện cũ và khởi tạo đúng bộ nhận diện mới khi đổi ngôn ngữ nguồn.
     */
    private fun getOrSwitchRecognizerLocked(targetScript: OcrScript): TextRecognizer {
        val current = activeRecognizer
        if (current != null && activeScript == targetScript) {
            return current
        }

        runCatching { current?.close() }

        val created = when (targetScript) {
            OcrScript.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            OcrScript.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            OcrScript.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            OcrScript.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        }

        activeScript = targetScript
        activeRecognizer = created
        Log.i(TAG, "Đã chuyển bộ nhận diện ML Kit OCR sang: $targetScript")
        return created
    }

    private fun isValidComicTextUnit(
        text: String,
        box: Rect,
        safeTop: Int,
        safeBottom: Int,
        bmpWidth: Int,
        bmpHeight: Int
    ): Boolean {
        if (text.isBlank()) return false
        if (box.width() < 8 || box.height() < 8) return false
        // Bỏ qua đồng hồ, phần trăm pin, sóng trên thanh Status Bar hoặc thanh điều hướng đáy
        if (box.bottom <= safeTop + 4 || box.top >= safeBottom - 4) return false
        if (box.right <= 0 || box.left >= bmpWidth || box.bottom <= 0 || box.top >= bmpHeight) return false
        // Bỏ qua ký tự nhiễu 1 ký tự không phải chữ cái/chữ số
        if (text.length == 1 && !Character.isLetterOrDigit(text[0])) return false
        return true
    }

    /**
     * Thuật toán gom nhóm Union-Find các dòng chữ nằm gần nhau trong cùng một khung bóng thoại.
     */
    private fun groupUnitsIntoBubbles(
        units: List<AtomicTextUnit>,
        script: OcrScript
    ): List<List<AtomicTextUnit>> {
        val n = units.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) {
                root = parent[root]
            }
            var curr = x
            while (curr != root) {
                val next = parent[curr]
                parent[curr] = root
                curr = next
            }
            return root
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (areInSameSpeechBubble(units[i], units[j], script)) {
                    union(i, j)
                }
            }
        }

        return units.indices
            .groupBy { find(it) }
            .values
            .map { indices -> indices.map { units[it] } }
            .sortedWith(
                compareBy<List<AtomicTextUnit>> { group -> group.minOf { it.rect.top } / 40 }
                    .thenBy { group -> group.minOf { it.rect.left } }
            )
    }

    /**
     * Kiểm tra 2 dòng/cột chữ có thuộc cùng một bóng thoại truyện tranh hay không dựa trên:
     * - Tỷ lệ cỡ chữ tương đồng (không gộp chữ thoại với số trang hoặc SFX quá lớn/quá nhỏ)
     * - Khoảng cách dọc/ngang chuẩn hóa theo kích thước dòng/cột và độ chồng lấp chiếu (projection overlap).
     */
    private fun areInSameSpeechBubble(
        a: AtomicTextUnit,
        b: AtomicTextUnit,
        script: OcrScript
    ): Boolean {
        val ra = a.rect
        val rb = b.rect

        // Độ dày dòng (với chữ ngang) hoặc độ rộng cột (với chữ dọc) luôn xấp xỉ cạnh nhỏ hơn của Rect dòng
        val scaleA = min(ra.width(), ra.height()).coerceAtLeast(14)
        val scaleB = min(rb.width(), rb.height()).coerceAtLeast(14)

        val scaleRatio = max(scaleA, scaleB).toFloat() / min(scaleA, scaleB).toFloat()
        if (scaleRatio > 2.35f) return false

        val avgScale = (scaleA + scaleB) * 0.5f

        val horizontalGap = max(0, max(ra.left, rb.left) - min(ra.right, rb.right))
        val verticalGap = max(0, max(ra.top, rb.top) - min(ra.bottom, rb.bottom))

        val horizontalOverlap = min(ra.right, rb.right) - max(ra.left, rb.left)
        val verticalOverlap = min(ra.bottom, rb.bottom) - max(ra.top, rb.top)

        val minWidth = min(ra.width(), rb.width()).coerceAtLeast(1)
        val minHeight = min(ra.height(), rb.height()).coerceAtLeast(1)

        // Trường hợp 1: Hai khung giao nhau trực tiếp hoặc chạm sát nhau
        if (horizontalGap <= avgScale * 0.35f && verticalGap <= avgScale * 0.35f) {
            return true
        }

        // Trường hợp 2: Các dòng ngang xếp chồng từ trên xuống (Webtoon, Manhwa, Comic Âu-Mỹ)
        val centerAlignedHorizontally = abs(ra.centerX() - rb.centerX()) <= max(ra.width(), rb.width()) * 0.48f
        val hasHorizontalOverlap = horizontalOverlap >= minWidth * 0.25f || centerAlignedHorizontally
        if (hasHorizontalOverlap && verticalGap <= avgScale * 1.15f) {
            return true
        }

        // Trường hợp 3: Hai cụm từ nằm cùng một dòng ngang bị OCR tách rời nhẹ
        if (verticalOverlap >= minHeight * 0.55f && horizontalGap <= avgScale * 1.25f) {
            return true
        }

        // Trường hợp 4: Các cột chữ dọc xếp cạnh nhau từ phải sang trái (Manga Nhật / Manhua Trung)
        val supportsVerticalColumns = script == OcrScript.JAPANESE || script == OcrScript.CHINESE
        val looksVertical = ra.height() > ra.width() * 1.2f || rb.height() > rb.width() * 1.2f
        if (supportsVerticalColumns && looksVertical) {
            val centerAlignedVertically = abs(ra.centerY() - rb.centerY()) <= max(ra.height(), rb.height()) * 0.45f
            val hasVerticalColumnOverlap = verticalOverlap >= minHeight * 0.30f || centerAlignedVertically
            if (hasVerticalColumnOverlap && horizontalGap <= avgScale * 1.35f) {
                return true
            }
        }

        return false
    }

    /**
     * Nối các dòng trong cùng một bóng thoại theo đúng chiều đọc ngôn ngữ gốc:
     * - Manga/Manhua cột dọc: đọc từ Cột Phải -> Cột Trái, trong mỗi cột từ Trên -> Dưới.
     * - Truyện chữ ngang: đọc từ Trên -> Dưới, trong mỗi dòng từ Trái -> Phải.
     */
    private fun mergeBubbleLinesInReadingOrder(
        group: List<AtomicTextUnit>,
        script: OcrScript
    ): String {
        if (group.size == 1) return group[0].text

        val verticalCount = group.count { it.rect.height() > it.rect.width() * 1.35f }
        val isVerticalCjk = (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) &&
            verticalCount * 2 >= group.size

        val avgUnitScale = group.map { min(it.rect.width(), it.rect.height()) }
            .average()
            .toInt()
            .coerceAtLeast(16)

        val sorted = if (isVerticalCjk) {
            group.sortedWith(
                compareByDescending<AtomicTextUnit> { it.rect.centerX() / (avgUnitScale / 2 + 1) }
                    .thenBy { it.rect.top }
            )
        } else {
            group.sortedWith(
                compareBy<AtomicTextUnit> { it.rect.centerY() / (avgUnitScale / 2 + 1) }
                    .thenBy { it.rect.left }
            )
        }

        val isCjkWithoutSpaces = script == OcrScript.JAPANESE || script == OcrScript.CHINESE
        val builder = StringBuilder()
        for (unit in sorted) {
            val part = unit.text.trim()
            if (part.isEmpty()) continue
            if (builder.isEmpty()) {
                builder.append(part)
            } else if (isCjkWithoutSpaces) {
                builder.append(part)
            } else if (builder.endsWith("-") && builder.length > 1) {
                // Xử lý từ tiếng Anh/Pháp bị gạch nối xuống dòng trong bóng thoại hẹp
                builder.setLength(builder.length - 1)
                builder.append(part)
            } else {
                builder.append(' ').append(part)
            }
        }
        return builder.toString().trim()
    }

    private fun computeUnionRect(
        group: List<AtomicTextUnit>,
        bmpWidth: Int,
        bmpHeight: Int
    ): Rect {
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE

        for (u in group) {
            left = min(left, u.rect.left)
            top = min(top, u.rect.top)
            right = max(right, u.rect.right)
            bottom = max(bottom, u.rect.bottom)
        }

        // Mở rộng nhẹ 3px mỗi cạnh để che sạch nét chữ gốc ở sát mép
        val pad = 3
        return Rect(
            (left - pad).coerceIn(0, bmpWidth),
            (top - pad).coerceIn(0, bmpHeight),
            (right + pad).coerceIn(0, bmpWidth),
            (bottom + pad).coerceIn(0, bmpHeight)
        )
    }

    /**
     * Lấy mẫu màu nền trung bình từ các điểm ảnh dọc theo 4 cạnh viền của Rect.
     * Lọc bỏ các điểm mực đen chữ viết nếu đa số viền là nền sáng của bóng thoại để màu đè lên tự nhiên nhất.
     */
    private fun sampleBorderBackgroundColor(bitmap: Bitmap, rect: Rect): Int {
        if (bitmap.isRecycled || rect.width() <= 2 || rect.height() <= 2) {
            return Color.WHITE
        }

        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val left = rect.left.coerceIn(0, maxX)
        val right = (rect.right - 1).coerceIn(left, maxX)
        val top = rect.top.coerceIn(0, maxY)
        val bottom = (rect.bottom - 1).coerceIn(top, maxY)

        val samples = ArrayList<Int>(56)
        val steps = 14

        for (i in 0..steps) {
            val x = left + ((right - left) * i) / steps
            samples.add(bitmap.getPixel(x, top))
            samples.add(bitmap.getPixel(x, bottom))
        }
        for (i in 1 until steps) {
            val y = top + ((bottom - top) * i) / steps
            samples.add(bitmap.getPixel(left, y))
            samples.add(bitmap.getPixel(right, y))
        }

        if (samples.isEmpty()) return Color.WHITE

        // Nếu phần lớn điểm viền là nền giấy sáng (luminance > 185), loại bỏ vài điểm nét mực tối vô tình cắt qua viền
        val brightSamples = samples.filter { pixelLuminance(it) >= 185 }
        val effectiveSamples = if (brightSamples.size >= samples.size * 0.55f) {
            brightSamples
        } else {
            samples
        }

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (px in effectiveSamples) {
            sumR += Color.red(px)
            sumG += Color.green(px)
            sumB += Color.blue(px)
        }
        val count = effectiveSamples.size
        return Color.rgb(
            (sumR / count).toInt().coerceIn(0, 255),
            (sumG / count).toInt().coerceIn(0, 255),
            (sumB / count).toInt().coerceIn(0, 255)
        )
    }

    private fun pickContrastingTextColor(backgroundColor: Int): Int {
        return if (pixelLuminance(backgroundColor) >= 145) {
            Color.rgb(17, 24, 39) // Chữ đen đậm sắc nét trên nền bóng thoại sáng
        } else {
            Color.rgb(248, 250, 252) // Chữ trắng sáng trên khung dẫn truyện nền tối
        }
    }

    private fun pixelLuminance(color: Int): Int {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return ((299 * r + 587 * g + 114 * b) / 1000)
    }

    fun close() {
        val recognizer = activeRecognizer
        activeRecognizer = null
        activeScript = null
        runCatching { recognizer?.close() }
    }

    private data class AtomicTextUnit(
        val text: String,
        val rect: Rect
    )

    companion object {
        private const val TAG = "OcrProcessor"
    }
}
