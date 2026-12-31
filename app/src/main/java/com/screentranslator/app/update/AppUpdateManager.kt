package com.screentranslator.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.screentranslator.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

data class ReleaseUpdateInfo(
    val tagName: String,
    val versionName: String,
    val remoteVersionCode: Int,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val htmlReleaseUrl: String
) {
    val apkSizeMbText: String
        get() = if (apkSizeBytes > 0) {
            String.format("%.1f MB", apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "APK"
        }
}

sealed interface OtaUpdateUiState {
    data object Idle : OtaUpdateUiState
    data object Checking : OtaUpdateUiState
    data class UpToDate(val currentVersionText: String) : OtaUpdateUiState
    data class UpdateAvailable(val info: ReleaseUpdateInfo) : OtaUpdateUiState
    data class Downloading(
        val info: ReleaseUpdateInfo,
        val progressPercent: Int,
        val downloadedMb: String,
        val totalMb: String
    ) : OtaUpdateUiState
    data class ReadyToInstall(
        val info: ReleaseUpdateInfo,
        val apkFile: File
    ) : OtaUpdateUiState
    data class Error(val message: String) : OtaUpdateUiState
}

/**
 * Quản lý kết nối cập nhật OTA trực tiếp từ GitHub Releases của repository:
 * 1. Truy vấn bản Release mới nhất qua GitHub REST API.
 * 2. So sánh remoteVersionCode với BuildConfig.VERSION_CODE đang cài trên điện thoại.
 * 3. Tải trực tiếp file .apk (không qua .zip) vào bộ nhớ đệm kèm thanh tiến trình thời gian thực.
 * 4. Mở hộp thoại Package Installer gốc của Android qua FileProvider để cập nhật đè giữ nguyên dữ liệu.
 */
class AppUpdateManager(private val context: Context) {

    private val versionCodeRegex = Regex("\\[versionCode:(\\d+)]")
    private val semverPatchRegex = Regex("v?1\\.1\\.(\\d+)")

    /**
     * Kiểm tra bản phát hành mới nhất trên GitHub Releases.
     */
    suspend fun checkForLatestRelease(): Result<ReleaseUpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val apiUrl =
                "https://api.github.com/repos/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}/releases/latest"
            val conn = openConnectionFollowingRedirects(
                targetUrl = apiUrl,
                acceptHeader = "application/vnd.github+json"
            )

            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    // Repository chưa có bản Release nào được phát hành
                    return@runCatching null
                }
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub API trả về mã HTTP $code")
                }

                val bodyJson = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(bodyJson)

                val tagName = root.optString("tag_name", "").trim()
                val htmlUrl = root.optString("html_url", "").trim()
                val rawBody = root.optString("body", "").trim()

                val assets = root.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = 0L

                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url", "")
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }

                if (apkUrl.isBlank()) {
                    return@runCatching null
                }

                val remoteVersionCode = extractRemoteVersionCode(tagName, rawBody)
                val cleanNotes = rawBody
                    .replace(versionCodeRegex, "")
                    .trim()
                    .ifBlank { "Bản cập nhật tính năng và tối ưu hiệu năng mới nhất." }

                val info = ReleaseUpdateInfo(
                    tagName = tagName,
                    versionName = tagName.removePrefix("v"),
                    remoteVersionCode = remoteVersionCode,
                    releaseNotes = cleanNotes,
                    apkDownloadUrl = apkUrl,
                    apkSizeBytes = apkSize,
                    htmlReleaseUrl = htmlUrl
                )

                if (isNewerThanInstalled(info)) info else null
            } finally {
                conn.disconnect()
            }
        }.onFailure { e ->
            Log.e(TAG, "Lỗi kiểm tra cập nhật OTA từ GitHub", e)
        }
    }

    /**
     * Tải trực tiếp file .apk mới về thư mục cache/updates/ của ứng dụng.
     */
    suspend fun downloadUpdateApk(
        info: ReleaseUpdateInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
            }

            // Dọn các file APK cập nhật cũ để không chiếm bộ nhớ điện thoại
            updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

            val tempFile = File(updatesDir, "ScreenTranslator-update.apk.part")
            val finalFile = File(updatesDir, "ScreenTranslator-${info.versionName}.apk")

            val conn = openConnectionFollowingRedirects(
                targetUrl = info.apkDownloadUrl,
                acceptHeader = "application/octet-stream"
            )

            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Không thể tải file APK (HTTP $code)")
                }

                val contentLength = conn.contentLengthLong.takeIf { it > 0 } ?: info.apkSizeBytes
                var downloaded = 0L
                var lastReportedPercent = -1

                conn.inputStream.buffered(32 * 1024).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read

                            val percent = if (contentLength > 0) {
                                ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (percent != lastReportedPercent) {
                                lastReportedPercent = percent
                                onProgress(percent, downloaded, contentLength)
                            }
                        }
                        output.flush()
                    }
                }

                if (tempFile.length() < MIN_VALID_APK_BYTES) {
                    tempFile.delete()
                    throw IllegalStateException("File APK tải về không hợp lệ hoặc bị gián đoạn.")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }

                finalFile
            } finally {
                conn.disconnect()
            }
        }.onFailure { e ->
            Log.e(TAG, "Lỗi khi tải file APK cập nhật", e)
        }
    }

    fun canRequestPackageInstalls(): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    /**
     * Khởi chạy hộp thoại Cài đặt / Cập nhật ứng dụng của hệ thống Android qua FileProvider.
     */
    fun launchApkInstaller(apkFile: File): Boolean {
        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            true
        }.onFailure { e ->
            Log.e(TAG, "Không thể mở trình cài đặt APK", e)
        }.getOrDefault(false)
    }

    private fun isNewerThanInstalled(info: ReleaseUpdateInfo): Boolean {
        if (info.remoteVersionCode > 0) {
            return info.remoteVersionCode > BuildConfig.VERSION_CODE
        }
        return info.versionName.isNotBlank() && info.versionName != BuildConfig.VERSION_NAME
    }

    private fun extractRemoteVersionCode(tagName: String, body: String): Int {
        versionCodeRegex.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        semverPatchRegex.find(tagName)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { runNum ->
            return 100 + runNum
        }
        return 0
    }

    private fun openConnectionFollowingRedirects(
        targetUrl: String,
        acceptHeader: String
    ): HttpURLConnection {
        var currentUrl = targetUrl
        repeat(5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "ScreenTranslator-Android/${BuildConfig.VERSION_NAME}")
            }
            val status = conn.responseCode
            if (status in listOf(301, 302, 303, 307, 308)) {
                val nextLocation = conn.getHeaderField("Location")
                conn.disconnect()
                if (!nextLocation.isNullOrBlank()) {
                    currentUrl = URL(URL(currentUrl), nextLocation).toString()
                    return@repeat
                }
            }
            return conn
        }
        throw IllegalStateException("Quá nhiều lần chuyển hướng HTTP khi kết nối GitHub")
    }

    companion object {
        private const val TAG = "AppUpdateManager"
        private const val MIN_VALID_APK_BYTES = 1_000_000L
    }
}
