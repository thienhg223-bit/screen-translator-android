package com.screentranslator.app.translation

import android.util.Log
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.service.ServiceStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Triển khai TranslatorRepository sử dụng Google ML Kit On-device Translation kết hợp LruCache:
 * - LruCache lưu tạm tối đa 300 câu đã dịch giúp hiển thị tức thì (0ms) nếu gặp lại câu cũ.
 * - Tự động kiểm tra và gọi downloadModelIfNeeded() kèm callback thông báo trạng thái tiếng Việt
 *   nếu gói ngôn ngữ offline chưa có trên máy.
 */
class MlKitTranslatorRepository(
    cacheMaxEntries: Int = 300
) : TranslatorRepository {

    private val translationCache = LruCache<String, String>(cacheMaxEntries)
    private val remoteModelManager = RemoteModelManager.getInstance()

    private val translatorMutex = Mutex()
    private var activePairKey: String? = null
    private var activeTranslator: Translator? = null

    // Ghi nhớ nhanh các mã ngôn ngữ đã xác nhận tải xong trong phiên để không phải IPC kiểm tra mỗi khung hình
    private val verifiedDownloadedCodes = ConcurrentHashMap.newKeySet<String>()

    override suspend fun translate(
        text: String,
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)?
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return@withContext Result.success("")
        if (sourceLangCode == targetLangCode) return@withContext Result.success(cleaned)

        val cacheKey = buildCacheKey(sourceLangCode, targetLangCode, cleaned)
        translationCache.get(cacheKey)?.let { cached ->
            return@withContext Result.success(cached)
        }

        return@withContext try {
            val translator = ensureTranslatorAndModelReady(
                sourceLangCode = sourceLangCode,
                targetLangCode = targetLangCode,
                onDownloadStateChanged = onDownloadStateChanged
            )

            val translated = translator.translate(cleaned).await().trim()
            if (translated.isNotEmpty()) {
                translationCache.put(cacheKey, translated)
            }
            Result.success(translated.ifEmpty { cleaned })
        } catch (t: Throwable) {
            Log.e(TAG, "Lỗi dịch ML Kit ($sourceLangCode -> $targetLangCode)", t)
            Result.failure(t)
        }
    }

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)?
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext Result.success(emptyList())
        if (sourceLangCode == targetLangCode) return@withContext Result.success(texts)

        return@withContext try {
            val translator = ensureTranslatorAndModelReady(
                sourceLangCode = sourceLangCode,
                targetLangCode = targetLangCode,
                onDownloadStateChanged = onDownloadStateChanged
            )

            val results = ArrayList<String>(texts.size)
            for (raw in texts) {
                val cleaned = raw.trim()
                if (cleaned.isEmpty()) {
                    results.add("")
                    continue
                }
                val cacheKey = buildCacheKey(sourceLangCode, targetLangCode, cleaned)
                val cached = translationCache.get(cacheKey)
                if (cached != null) {
                    results.add(cached)
                } else {
                    val translated = runCatching {
                        translator.translate(cleaned).await().trim()
                    }.getOrDefault(cleaned)
                    if (translated.isNotEmpty()) {
                        translationCache.put(cacheKey, translated)
                    }
                    results.add(translated.ifEmpty { cleaned })
                }
            }
            Result.success(results)
        } catch (t: Throwable) {
            Log.e(TAG, "Lỗi dịch batch ML Kit ($sourceLangCode -> $targetLangCode)", t)
            Result.failure(t)
        }
    }

    private suspend fun ensureTranslatorAndModelReady(
        sourceLangCode: String,
        targetLangCode: String,
        onDownloadStateChanged: ((isDownloading: Boolean, statusMessage: String?) -> Unit)?
    ): Translator {
        return translatorMutex.withLock {
            val pairKey = "$sourceLangCode->$targetLangCode"
            val translator = if (activeTranslator != null && activePairKey == pairKey) {
                activeTranslator!!
            } else {
                runCatching { activeTranslator?.close() }
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(sourceLangCode)
                    .setTargetLanguage(targetLangCode)
                    .build()
                Translation.getClient(options).also {
                    activePairKey = pairKey
                    activeTranslator = it
                }
            }

            val needCheckSrc = !verifiedDownloadedCodes.contains(sourceLangCode)
            val needCheckDst = !verifiedDownloadedCodes.contains(targetLangCode)

            if (needCheckSrc || needCheckDst) {
                val srcDownloaded = if (needCheckSrc) {
                    isModelPresent(sourceLangCode)
                } else true
                val dstDownloaded = if (needCheckDst) {
                    isModelPresent(targetLangCode)
                } else true

                if (!srcDownloaded || !dstDownloaded) {
                    val srcName = LanguageCatalog.fromCode(sourceLangCode).displayNameVi
                    val dstName = LanguageCatalog.fromCode(targetLangCode).displayNameVi
                    val msg = "Đang tải gói ngôn ngữ offline ($srcName → $dstName)..."
                    onDownloadStateChanged?.invoke(true, msg)
                    try {
                        val conditions = DownloadConditions.Builder().build()
                        translator.downloadModelIfNeeded(conditions).await()
                        verifiedDownloadedCodes.add(sourceLangCode)
                        verifiedDownloadedCodes.add(targetLangCode)
                        ServiceStateHolder.notifyModelChanged(sourceLangCode)
                        ServiceStateHolder.notifyModelChanged(targetLangCode)
                    } finally {
                        onDownloadStateChanged?.invoke(false, null)
                    }
                } else {
                    verifiedDownloadedCodes.add(sourceLangCode)
                    verifiedDownloadedCodes.add(targetLangCode)
                }
            }

            translator
        }
    }

    private suspend fun isModelPresent(langCode: String): Boolean {
        return runCatching {
            val model = TranslateRemoteModel.Builder(langCode).build()
            remoteModelManager.isModelDownloaded(model).await()
        }.getOrDefault(false)
    }

    private fun buildCacheKey(src: String, dst: String, normalizedText: String): String {
        return "$src|$dst|$normalizedText"
    }

    override fun invalidateVerifiedModel(langCode: String) {
        verifiedDownloadedCodes.remove(langCode)
    }

    override fun clearCache() {
        translationCache.evictAll()
    }

    override fun close() {
        val old = activeTranslator
        activeTranslator = null
        activePairKey = null
        runCatching { old?.close() }
    }

    companion object {
        private const val TAG = "MlKitTranslatorRepo"
    }
}
