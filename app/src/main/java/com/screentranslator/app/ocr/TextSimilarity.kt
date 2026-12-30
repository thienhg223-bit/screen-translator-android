package com.screentranslator.app.ocr

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Thuật toán tính độ tương đồng văn bản (Normalized Levenshtein Similarity)
 * dùng cho Video Mode để bỏ qua việc dịch lại câu phụ đề cũ khi độ giống nhau > 85%.
 */
object TextSimilarity {

    private val whitespaceRegex = Regex("\\s+")

    /**
     * Trả về độ tương đồng trong đoạn [0.0, 1.0].
     */
    fun calculateSimilarity(first: String, second: String): Double {
        val a = normalize(first)
        val b = normalize(second)

        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0

        val maxLen = max(a.length, b.length)
        val distance = levenshteinDistance(a, b)
        return (1.0 - distance.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    fun isSimilarAboveThreshold(
        previous: String,
        current: String,
        threshold: Double = 0.85
    ): Boolean {
        if (previous.isBlank() || current.isBlank()) return false
        return calculateSimilarity(previous, current) > threshold
    }

    private fun normalize(input: String): String {
        return input
            .trim()
            .replace(whitespaceRegex, " ")
            .lowercase(Locale.ROOT)
    }

    /**
     * Khoảng cách Levenshtein tối ưu bộ nhớ O(min(M, N)) không cấp phát mảng 2 chiều.
     */
    private fun levenshteinDistance(s1: String, s2: String): Int {
        val (shorter, longer) = if (s1.length <= s2.length) s1 to s2 else s2 to s1
        val shortLen = shorter.length
        val longLen = longer.length

        var prevRow = IntArray(shortLen + 1) { it }
        var currRow = IntArray(shortLen + 1)

        for (i in 1..longLen) {
            currRow[0] = i
            val longChar = longer[i - 1]
            for (j in 1..shortLen) {
                val cost = if (shorter[j - 1] == longChar) 0 else 1
                currRow[j] = min(
                    min(currRow[j - 1] + 1, prevRow[j] + 1),
                    prevRow[j - 1] + cost
                )
            }
            val tmp = prevRow
            prevRow = currRow
            currRow = tmp
        }

        return prevRow[shortLen]
    }
}
