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
import kotlin.math.roundToInt

/**
 * Kết quả OCR phụ đề trong vùng ROI (Video Mode) kèm đúng khung tọa độ & cỡ phông chữ gốc
 * để vẽ chữ dịch đè trực tiếp lên đúng chữ gốc mà không bị nhảy vị trí.
 */
data class SubtitleOcrResult(
    val text: String,
    val localBoundingBox: Rect,
    val sourceTextSizePx: Float
)

/**
 * Một khung thoại truyện tranh đã được gom nhóm chính xác kèm màu nền viền và cỡ phông chữ gốc.
 */
data class ComicTextCluster(
    val combinedText: String,
    val boundingBox: Rect,
    val backgroundColor: Int,
    val textColor: Int,
    val sourceTextSizePx: Float,
    val isParagraphLeftAligned: Boolean = false
)

/**
 * Bộ xử lý OCR tốc độ cao dựa trên Google ML Kit Text Recognition v2:
 * - Tự động downscale ảnh độ phân giải lớn xuống ~960px trước khi OCR (nhanh gấp 2–2.5 lần) rồi ánh xạ chuẩn tọa độ về màn hình gốc.
 * - Đo chính xác cỡ phông chữ gốc (sourceTextSizePx) từ chiều cao dòng (hoặc độ rộng cột dọc CJK) để chữ dịch có kích thước tương đương chữ gốc.
 * - Siết chặt thuật toán gom nhóm Union-Find cho Comic Mode để không gộp nhầm 2 khung thoại cạnh nhau.
 */
class OcrProcessor {

    private val recognizerMutex = Mutex()
    private var activeScript: OcrScript? = null
    private var activeRecognizer: TextRecognizer? = null

    /**
     * Khởi tạo sẵn bộ nhận diện OCR ngầm để lần quét đầu tiên phản hồi ngay lập tức.
     */
    suspend fun warmUp(script: OcrScript) = withContext(Dispatchers.Default) {
        recognizerMutex.withLock {
            runCatching { getOrSwitchRecognizerLocked(script) }
        }
    }

    /**
     * Nhận diện văn bản trong vùng ROI đã cắt cho Video Mode kèm tọa độ thực & cỡ chữ gốc.
     */
    suspend fun recognizeSubtitleWithBounds(
        roiBitmap: Bitmap,
        script: OcrScript
    ): SubtitleOcrResult? = withContext(Dispatchers.Default) {
        if (roiBitmap.isRecycled) return@withContext null

        val visionText = runRecognitionSafely(roiBitmap, script) ?: return@withContext null

        val validLines = visionText.textBlocks
            .flatMap { it.lines }
            .filter { it.text.isNotBlank() && it.boundingBox != null }
            .sortedWith(
                compareBy<Text.Line> { (it.boundingBox?.centerY() ?: 0) / 14 }
                    .thenBy { it.boundingBox?.left ?: 0 }
            )

        if (validLines.isEmpty()) return@withContext null

        val separator = if (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) "" else " "
        val fullText = validLines.joinToString(separator = separator) { it.text.trim() }.trim()
        if (fullText.isBlank()) return@withContext null

        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        val lineHeights = ArrayList<Int>(validLines.size)

        for (line in validLines) {
            val box = line.boundingBox ?: continue
            left = min(left, box.left)
            top = min(top, box.top)
            right = max(right, box.right)
            bottom = max(bottom, box.bottom)
            if (box.height() >= 8) {
                lineHeights.add(box.height())
            }
        }

        if (left >= right || top >= bottom) return@withContext null

        // Chiều cao boundingBox của ML Kit là Cap Height (~75-80% em-square fontSize) -> nhân 1.16f để khớp cỡ chữ gốc
        val medianLineHeight = computeMedianInt(lineHeights).coerceAtLeast(18)
        val estimatedFontPx = (medianLineHeight * 1.16f).coerceAtLeast(18f)

        SubtitleOcrResult(
            text = fullText,
            localBoundingBox = Rect(
                left.coerceIn(0, roiBitmap.width),
                top.coerceIn(0, roiBitmap.height),
                right.coerceIn(0, roiBitmap.width),
                bottom.coerceIn(0, roiBitmap.height)
            ),
            sourceTextSizePx = estimatedFontPx
        )
    }

    /**
     * Quét toàn màn hình cho Comic/Web Mode (downscale 720px giúp tăng tốc ML Kit OCR gần gấp đôi),
     * lọc bỏ URL/số thuần vô nghĩa, gom nhóm chính xác từng khối thoại và đo đúng cỡ phông chữ gốc.
     */
    suspend fun recognizeAndGroupComicPage(
        fullScreenBitmap: Bitmap,
        script: OcrScript,
        topSystemInsetPx: Int = 0,
        bottomSystemInsetPx: Int = 0
    ): List<ComicTextCluster> = withContext(Dispatchers.Default) {
        if (fullScreenBitmap.isRecycled) return@withContext emptyList()

        val origW = fullScreenBitmap.width
        val origH = fullScreenBitmap.height

        var scaledBitmap: Bitmap? = null
        val ocrBitmap: Bitmap
        val invScaleX: Float
        val invScaleY: Float

        if (origW > MAX_COMIC_OCR_WIDTH_PX) {
            val targetW = MAX_COMIC_OCR_WIDTH_PX
            val targetH = ((origH.toLong() * targetW) / origW).toInt().coerceAtLeast(1)
            scaledBitmap = Bitmap.createScaledBitmap(fullScreenBitmap, targetW, targetH, false)
            ocrBitmap = scaledBitmap
            invScaleX = origW.toFloat() / targetW.toFloat()
            invScaleY = origH.toFloat() / targetH.toFloat()
        } else {
            ocrBitmap = fullScreenBitmap
            invScaleX = 1f
            invScaleY = 1f
        }

        val visionText = try {
            runRecognitionSafely(ocrBitmap, script)
        } finally {
            if (scaledBitmap != null && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
        } ?: return@withContext emptyList()

        val safeTop = topSystemInsetPx.coerceAtLeast(0)
        val safeBottom = (origH - bottomSystemInsetPx.coerceAtLeast(0)).coerceAtLeast(safeTop + 1)

        val rawUnits = mutableListOf<AtomicTextUnit>()
        for (block in visionText.textBlocks) {
            val lines = block.lines
            if (lines.isNotEmpty()) {
                for (line in lines) {
                    val box = line.boundingBox ?: continue
                    val mappedBox = scaleRectToOriginal(box, invScaleX, invScaleY, origW, origH)
                    val clean = line.text.trim()
                    if (!isValidComicTextUnit(clean, mappedBox, safeTop, safeBottom, origW, origH)) continue
                    rawUnits.add(AtomicTextUnit(clean, mappedBox))
                }
            } else {
                val box = block.boundingBox ?: continue
                val mappedBox = scaleRectToOriginal(box, invScaleX, invScaleY, origW, origH)
                val clean = block.text.trim()
                if (!isValidComicTextUnit(clean, mappedBox, safeTop, safeBottom, origW, origH)) continue
                rawUnits.add(AtomicTextUnit(clean, mappedBox))
            }
        }

        if (rawUnits.isEmpty()) return@withContext emptyList()

        val groupedUnits = groupUnitsIntoBubbles(rawUnits, script)

        groupedUnits.mapNotNull { group ->
            val combinedText = mergeBubbleLinesInReadingOrder(group, script)
            if (combinedText.isBlank() || shouldSkipNonTranslatableText(combinedText)) return@mapNotNull null

            val sourceFontPx = estimateClusterSourceFontSizePx(group, script)
            val unionRect = computeUnionRect(group, origW, origH, sourceFontPx)
            val bgColor = sampleBorderBackgroundColor(fullScreenBitmap, unionRect)
            val fgColor = pickContrastingTextColor(bgColor)
            val isWideParagraph = group.size >= 3 && unionRect.width() >= (origW * 0.52f)

            ComicTextCluster(
                combinedText = combinedText,
                boundingBox = unionRect,
                backgroundColor = bgColor,
                textColor = fgColor,
                sourceTextSizePx = sourceFontPx,
                isParagraphLeftAligned = isWideParagraph
            )
        }
    }

    private fun shouldSkipNonTranslatableText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length <= 1) return true
        // Bỏ qua URL/đường dẫn thanh địa chỉ trình duyệt (VD: ielts-fighter.com/tin-tuc/...)
        if (trimmed.contains("://") || trimmed.contains(".com/") || trimmed.contains(".vn/") ||
            trimmed.contains(".org/") || trimmed.contains(".net/") ||
            (trimmed.contains('/') && !trimmed.contains(' ') && trimmed.length >= 8)
        ) {
            return true
        }
        // Bỏ qua chuỗi chỉ toàn số, giờ giấc, ký hiệu (VD: 18:20, 1-13, 97%, 20)
        val hasAnyLetter = trimmed.any { Character.isLetter(it) }
        return !hasAnyLetter
    }

    private fun scaleRectToOriginal(
        src: Rect,
        invScaleX: Float,
        invScaleY: Float,
        maxW: Int,
        maxH: Int
    ): Rect {
        if (invScaleX == 1f && invScaleY == 1f) return Rect(src)
        return Rect(
            (src.left * invScaleX).roundToInt().coerceIn(0, maxW),
            (src.top * invScaleY).roundToInt().coerceIn(0, maxH),
            (src.right * invScaleX).roundToInt().coerceIn(0, maxW),
            (src.bottom * invScaleY).roundToInt().coerceIn(0, maxH)
        )
    }

    /**
     * Quy đổi chính xác từ chiều cao boundingBox thực của nét chữ (Cap Height ~78% em-square)
     * sang TextPaint.textSize bằng hệ số 1.18f để phông chữ dịch to rõ bằng đúng phông chữ gốc.
     */
    private fun estimateClusterSourceFontSizePx(
        group: List<AtomicTextUnit>,
        script: OcrScript
    ): Float {
        val verticalCount = group.count { it.rect.height() > it.rect.width() * 1.35f }
        val isVerticalCjk = (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) &&
            verticalCount * 2 >= group.size

        val glyphScales = group.map { unit ->
            if (isVerticalCjk) unit.rect.width() else unit.rect.height()
        }.filter { it >= 10 }

        val medianScale = computeMedianInt(glyphScales).coerceAtLeast(20)
        return (medianScale * 1.18f).coerceAtLeast(24f)
    }

    private fun computeMedianInt(values: List<Int>): Int {
        if (values.isEmpty()) return 24
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2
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
        if (box.bottom <= safeTop + 4 || box.top >= safeBottom - 4) return false
        if (box.right <= 0 || box.left >= bmpWidth || box.bottom <= 0 || box.top >= bmpHeight) return false
        if (text.length == 1 && !Character.isLetterOrDigit(text[0])) return false
        return true
    }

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
     * Ngưỡng gom nhóm chặt chẽ giúp chỉ gộp các dòng thực sự nằm trong cùng 1 bóng thoại,
     * tránh gộp nhầm 2 bóng thoại gần nhau gây lệch vị trí lớp chữ dịch.
     */
    private fun areInSameSpeechBubble(
        a: AtomicTextUnit,
        b: AtomicTextUnit,
        script: OcrScript
    ): Boolean {
        val ra = a.rect
        val rb = b.rect

        val scaleA = min(ra.width(), ra.height()).coerceAtLeast(14)
        val scaleB = min(rb.width(), rb.height()).coerceAtLeast(14)

        val scaleRatio = max(scaleA, scaleB).toFloat() / min(scaleA, scaleB).toFloat()
        if (scaleRatio > 1.85f) return false

        val avgScale = (scaleA + scaleB) * 0.5f

        val horizontalGap = max(0, max(ra.left, rb.left) - min(ra.right, rb.right))
        val verticalGap = max(0, max(ra.top, rb.top) - min(ra.bottom, rb.bottom))

        val horizontalOverlap = min(ra.right, rb.right) - max(ra.left, rb.left)
        val verticalOverlap = min(ra.bottom, rb.bottom) - max(ra.top, rb.top)

        val minWidth = min(ra.width(), rb.width()).coerceAtLeast(1)
        val minHeight = min(ra.height(), rb.height()).coerceAtLeast(1)

        // 1. Hai dòng chạm sát nhau
        if (horizontalGap <= avgScale * 0.25f && verticalGap <= avgScale * 0.25f) {
            return true
        }

        // 2. Các dòng ngang xếp chồng trong cùng một bóng thoại (chồng lấp ngang rõ ràng & khoảng cách dòng <= 0.78x)
        val centerAlignedHorizontally = abs(ra.centerX() - rb.centerX()) <= max(ra.width(), rb.width()) * 0.35f
        val hasHorizontalOverlap = horizontalOverlap >= minWidth * 0.35f || centerAlignedHorizontally
        if (hasHorizontalOverlap && verticalGap <= avgScale * 0.78f) {
            return true
        }

        // 3. Hai cụm từ trên cùng một dòng ngang bị OCR tách rời nhẹ
        if (verticalOverlap >= minHeight * 0.60f && horizontalGap <= avgScale * 0.85f) {
            return true
        }

        // 4. Các cột chữ dọc xếp cạnh nhau trong bóng thoại Manga/Manhua
        val supportsVerticalColumns = script == OcrScript.JAPANESE || script == OcrScript.CHINESE
        val looksVertical = ra.height() > ra.width() * 1.25f || rb.height() > rb.width() * 1.25f
        if (supportsVerticalColumns && looksVertical) {
            val centerAlignedVertically = abs(ra.centerY() - rb.centerY()) <= max(ra.height(), rb.height()) * 0.35f
            val hasVerticalColumnOverlap = verticalOverlap >= minHeight * 0.35f || centerAlignedVertically
            if (hasVerticalColumnOverlap && horizontalGap <= avgScale * 0.90f) {
                return true
            }
        }

        return false
    }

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
        bmpHeight: Int,
        sourceFontPx: Float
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

        val padX = (sourceFontPx * 0.16f).roundToInt().coerceIn(5, 14)
        val padY = (sourceFontPx * 0.18f).roundToInt().coerceIn(5, 14)
        return Rect(
            (left - padX).coerceIn(0, bmpWidth),
            (top - padY).coerceIn(0, bmpHeight),
            (right + padX).coerceIn(0, bmpWidth),
            (bottom + padY).coerceIn(0, bmpHeight)
        )
    }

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

        val samples = ArrayList<Int>(40)
        val steps = 10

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
            Color.rgb(17, 24, 39)
        } else {
            Color.rgb(248, 250, 252)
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
        private const val MAX_COMIC_OCR_WIDTH_PX = 720
    }
}
