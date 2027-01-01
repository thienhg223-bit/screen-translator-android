package com.screentranslator.app.translation

/**
 * Abstraction cho tầng Dịch thuật (Repository Pattern).
 * Hiện tại dùng Google ML Kit On-device Translation; sau này có thể dễ dàng thay thế hoặc kết hợp
 * với GeminiTranslatorRepository hoặc DeepLTranslatorRepository mà không cần sửa Service hay UI.
 */
interface TranslatorRepository {

    /**
     * Dịch một câu/đoạn văn bản từ [sourceLangCode] sang [targetLangCode].
     *
     * @param onDownloadStateChanged Callback phát thông báo trạng thái khi cần tải gói ngôn ngữ lần đầu.
     */
    suspend fun translate(
        text: String,
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)? = null
    ): Result<String>

    /**
     * Dịch hàng loạt danh sách các bóng thoại (dùng cho Comic Mode).
     */
    suspend fun translateBatch(
        texts: List<String>,
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)? = null
    ): Result<List<String>>

    /**
     * Dịch cuốn chiếu theo thời gian thực: mỗi khối vừa dịch xong lập tức gọi [onItemTranslated]
     * để vẽ ngay lên màn hình thay vì chờ toàn trang xong mới hiển thị.
     */
    suspend fun translateProgressive(
        texts: List<String>,
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)? = null,
        onItemTranslated: (index: Int, translatedText: String) -> Unit
    ): Result<Unit>

    /**
     * Khởi động trước Translator & kiểm tra model ngầm ngay khi bật Service để lần dịch đầu tiên tức thì.
     */
    suspend fun warmUp(
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)? = null
    )

    fun invalidateVerifiedModel(langCode: String)

    fun clearCache()

    fun close()
}
