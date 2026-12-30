package com.screentranslator.app.translation

import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.screentranslator.app.service.ServiceStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Quản lý gói ngôn ngữ offline trên thiết bị thông qua ML Kit RemoteModelManager
 * (liệt kê các gói Đã tải, Tải gói ngôn ngữ mới và Xóa gói ngôn ngữ để giải phóng bộ nhớ).
 */
class OfflineModelManager {

    private val remoteModelManager = RemoteModelManager.getInstance()

    suspend fun getDownloadedLanguageCodes(): Set<String> = withContext(Dispatchers.IO) {
        runCatching {
            remoteModelManager
                .getDownloadedModels(TranslateRemoteModel::class.java)
                .await()
                .map { it.language.lowercase() }
                .toSet()
        }.getOrElse { e ->
            Log.e(TAG, "Không thể lấy danh sách gói ngôn ngữ đã tải", e)
            emptySet()
        }
    }

    suspend fun downloadLanguageModel(langCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val model = TranslateRemoteModel.Builder(langCode).build()
            val conditions = DownloadConditions.Builder().build()
            remoteModelManager.download(model, conditions).await()
            ServiceStateHolder.notifyModelChanged(langCode)
        }.onFailure { e ->
            Log.e(TAG, "Tải gói ngôn ngữ $langCode thất bại", e)
        }
    }

    suspend fun deleteLanguageModel(langCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val model = TranslateRemoteModel.Builder(langCode).build()
            remoteModelManager.deleteDownloadedModel(model).await()
            ServiceStateHolder.notifyModelChanged(langCode)
        }.onFailure { e ->
            Log.e(TAG, "Xóa gói ngôn ngữ $langCode thất bại", e)
        }
    }

    companion object {
        private const val TAG = "OfflineModelManager"
    }
}
