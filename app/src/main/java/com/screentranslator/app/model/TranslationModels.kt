package com.screentranslator.app.model

import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.nl.translate.TranslateLanguage
import java.util.Locale

/**
 * Ba chế độ dịch chuyên biệt của ứng dụng:
 * - SUBTITLE: Quét OCR phụ đề chữ có sẵn trong video (vùng ROI).
 * - AUDIO: Tự nghe giọng nói nhân vật trong phim (không cần phụ đề gốc) -> dịch trực tiếp ra phụ đề.
 * - COMIC: Quét toàn trang truyện tranh, gom nhóm bóng thoại & vẽ chữ dịch đè lên khung gốc.
 */
enum class TranslationMode(val displayNameVi: String) {
    SUBTITLE("Chế độ Video (Phụ đề)"),
    AUDIO("Chế độ Nghe phim (Giọng nói)"),
    COMIC("Chế độ Truyện tranh")
}

/**
 * Nguồn thu âm thanh cho chế độ Nghe phim (Voice Subtitle):
 * - INTERNAL_PLAYBACK: Thu trực tiếp tiếng bên trong phim (Android 13+, dùng được cả khi đeo tai nghe).
 * - MICROPHONE: Thu qua Micro loa ngoài (tương thích mọi máy & mọi app kể cả app chặn DRM).
 */
enum class AudioCaptureSource(val labelVi: String) {
    INTERNAL_PLAYBACK("🎧 Tiếng trong máy"),
    MICROPHONE("🎤 Micro (Loa ngoài)")
}

/**
 * Hệ chữ viết tương ứng với 4 bộ nhận diện ML Kit Text Recognition v2 đã tích hợp.
 */
enum class OcrScript(val badgeLabel: String) {
    LATIN("Latin"),
    CHINESE("Chinese"),
    JAPANESE("Japanese"),
    KOREAN("Korean")
}

/**
 * Thông tin ngôn ngữ được khởi tạo động từ TranslateLanguage.getAllLanguages() của ML Kit.
 */
data class LanguageOption(
    val code: String,
    val displayNameVi: String,
    val nativeName: String,
    val ocrScript: OcrScript
) {
    val shortCode: String get() = code.uppercase(Locale.ROOT)
}

/**
 * Một cặp ngôn ngữ Nguồn -> Đích (dùng cho danh sách 5 cặp ngôn ngữ gần nhất trên FloatingControlView).
 */
data class LanguagePair(
    val sourceCode: String,
    val targetCode: String
) {
    val shortLabel: String
        get() = "${sourceCode.uppercase(Locale.ROOT)} → ${targetCode.uppercase(Locale.ROOT)}"

    fun serialize(): String = "$sourceCode:$targetCode"

    companion object {
        fun deserialize(raw: String): LanguagePair? {
            val parts = raw.split(":")
            if (parts.size != 2) return null
            val src = parts[0].trim().lowercase(Locale.ROOT)
            val dst = parts[1].trim().lowercase(Locale.ROOT)
            if (src.isBlank() || dst.isBlank() || src == dst) return null
            return LanguagePair(src, dst)
        }
    }
}

/**
 * Danh mục ngôn ngữ lấy ĐỘNG 100% từ TranslateLanguage.getAllLanguages() (không hardcode danh sách),
 * tự động ánh xạ tên hiển thị Tiếng Việt rõ ràng và bộ nhận diện OCR tương ứng.
 */
object LanguageCatalog {

    private val vietnameseLocale = Locale("vi", "VN")

    // Bảng tên tiếng Việt chuẩn hóa để đảm bảo hiển thị tự nhiên trên mọi bản ROM Android
    private val vietnameseNameOverrides = mapOf(
        "vi" to "Tiếng Việt",
        "en" to "Tiếng Anh",
        "ja" to "Tiếng Nhật",
        "ko" to "Tiếng Hàn",
        "zh" to "Tiếng Trung",
        "fr" to "Tiếng Pháp",
        "es" to "Tiếng Tây Ban Nha",
        "de" to "Tiếng Đức",
        "ru" to "Tiếng Nga",
        "th" to "Tiếng Thái",
        "id" to "Tiếng Indonesia",
        "ms" to "Tiếng Mã Lai",
        "tl" to "Tiếng Tagalog (Philippines)",
        "pt" to "Tiếng Bồ Đào Nha",
        "it" to "Tiếng Ý",
        "nl" to "Tiếng Hà Lan",
        "pl" to "Tiếng Ba Lan",
        "tr" to "Tiếng Thổ Nhĩ Kỳ",
        "ar" to "Tiếng Ả Rập",
        "hi" to "Tiếng Hindi",
        "uk" to "Tiếng Ukraina",
        "cs" to "Tiếng Séc",
        "sv" to "Tiếng Thụy Điển",
        "da" to "Tiếng Đan Mạch",
        "fi" to "Tiếng Phần Lan",
        "no" to "Tiếng Na Uy",
        "el" to "Tiếng Hy Lạp",
        "he" to "Tiếng Do Thái",
        "hu" to "Tiếng Hungary",
        "ro" to "Tiếng Romania",
        "fa" to "Tiếng Ba Tư",
        "bn" to "Tiếng Bengal",
        "ta" to "Tiếng Tamil",
        "te" to "Tiếng Telugu",
        "ur" to "Tiếng Urdu"
    )

    // Các ngôn ngữ phổ biến được ưu tiên đưa lên đầu danh sách để dễ chọn nhanh
    private val priorityCodes = listOf(
        TranslateLanguage.VIETNAMESE,
        TranslateLanguage.ENGLISH,
        TranslateLanguage.JAPANESE,
        TranslateLanguage.KOREAN,
        TranslateLanguage.CHINESE,
        TranslateLanguage.FRENCH,
        TranslateLanguage.SPANISH,
        TranslateLanguage.GERMAN,
        TranslateLanguage.THAI,
        TranslateLanguage.INDONESIAN,
        TranslateLanguage.RUSSIAN
    )

    val allLanguages: List<LanguageOption> by lazy {
        val rawCodes: List<String> = TranslateLanguage.getAllLanguages()
        rawCodes
            .distinct()
            .map { code -> buildLanguageOption(code) }
            .sortedWith(
                compareBy<LanguageOption> { option ->
                    val idx = priorityCodes.indexOf(option.code)
                    if (idx >= 0) idx else Int.MAX_VALUE
                }.thenBy { it.displayNameVi }
            )
    }

    private val languageByCode: Map<String, LanguageOption> by lazy {
        allLanguages.associateBy { it.code }
    }

    val defaultSource: LanguageOption
        get() = fromCode(TranslateLanguage.ENGLISH)

    val defaultTarget: LanguageOption
        get() = fromCode(TranslateLanguage.VIETNAMESE)

    val defaultRecentPairs: List<LanguagePair> = listOf(
        LanguagePair(TranslateLanguage.ENGLISH, TranslateLanguage.VIETNAMESE),
        LanguagePair(TranslateLanguage.JAPANESE, TranslateLanguage.VIETNAMESE),
        LanguagePair(TranslateLanguage.KOREAN, TranslateLanguage.VIETNAMESE),
        LanguagePair(TranslateLanguage.CHINESE, TranslateLanguage.VIETNAMESE),
        LanguagePair(TranslateLanguage.FRENCH, TranslateLanguage.VIETNAMESE)
    )

    fun fromCode(code: String, fallbackCode: String = TranslateLanguage.ENGLISH): LanguageOption {
        val normalized = code.trim().lowercase(Locale.ROOT)
        return languageByCode[normalized]
            ?: languageByCode[fallbackCode]
            ?: buildLanguageOption(normalized.ifBlank { TranslateLanguage.ENGLISH })
    }

    fun resolveOcrScript(langCode: String): OcrScript {
        return when (langCode.lowercase(Locale.ROOT)) {
            TranslateLanguage.CHINESE -> OcrScript.CHINESE
            TranslateLanguage.JAPANESE -> OcrScript.JAPANESE
            TranslateLanguage.KOREAN -> OcrScript.KOREAN
            else -> OcrScript.LATIN
        }
    }

    /**
     * Chuyển mã ngôn ngữ ML Kit (en, ja, ko, zh, vi...) sang mã BCP-47 chuẩn cho SpeechRecognizer.
     */
    fun resolveSpeechLocaleTag(langCode: String): String {
        return when (langCode.lowercase(Locale.ROOT)) {
            "en" -> "en-US"
            "ja" -> "ja-JP"
            "ko" -> "ko-KR"
            "zh" -> "zh-CN"
            "vi" -> "vi-VN"
            "fr" -> "fr-FR"
            "es" -> "es-ES"
            "de" -> "de-DE"
            "ru" -> "ru-RU"
            "th" -> "th-TH"
            "id" -> "id-ID"
            "it" -> "it-IT"
            "pt" -> "pt-BR"
            "hi" -> "hi-IN"
            "ar" -> "ar-SA"
            else -> langCode.lowercase(Locale.ROOT)
        }
    }

    fun search(query: String): List<LanguageOption> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return allLanguages
        val q = trimmed.lowercase(vietnameseLocale)
        return allLanguages.filter { lang ->
            lang.displayNameVi.lowercase(vietnameseLocale).contains(q) ||
                lang.nativeName.lowercase(Locale.ROOT).contains(q) ||
                lang.code.lowercase(Locale.ROOT).contains(q)
        }
    }

    private fun buildLanguageOption(code: String): LanguageOption {
        val locale = Locale(code)
        val localizedVi = vietnameseNameOverrides[code] ?: run {
            val rawVi = locale.getDisplayLanguage(vietnameseLocale)
                .replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(vietnameseLocale) else ch.toString()
                }
            if (rawVi.startsWith("Tiếng", ignoreCase = true)) rawVi else "Tiếng $rawVi"
        }
        val native = locale.getDisplayLanguage(locale)
            .replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString()
            }
            .ifBlank { code.uppercase(Locale.ROOT) }

        return LanguageOption(
            code = code,
            displayNameVi = localizedVi,
            nativeName = native,
            ocrScript = resolveOcrScript(code)
        )
    }
}

/**
 * Khối văn bản đã gom nhóm kèm tọa độ màn hình, màu nền trung bình và cỡ chữ gốc đo được từ OCR
 * để vẽ chữ dịch đè khít đúng vị trí & đúng kích thước phông chữ gốc trên OverlayCanvasView.
 */
data class TranslatedTextOverlay(
    val originalText: String,
    val translatedText: String,
    val boundingBox: Rect,
    val backgroundColor: Int = Color.WHITE,
    val textColor: Int = Color.BLACK,
    val sourceTextSizePx: Float = 0f,
    val isParagraphLeftAligned: Boolean = false
)

/**
 * Trạng thái tải gói ngôn ngữ offline của ML Kit RemoteModelManager.
 */
enum class OfflineModelStatus {
    DOWNLOADED,
    DOWNLOADING,
    NOT_DOWNLOADED
}
