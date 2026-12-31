package com.screentranslator.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.screentranslator.app.BuildConfig
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.model.LanguageOption
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.OfflineModelStatus
import com.screentranslator.app.model.TranslationMode
import com.screentranslator.app.service.ScreenTranslateService
import com.screentranslator.app.ui.theme.ScreenTranslatorTheme
import com.screentranslator.app.update.OtaUpdateUiState
import com.screentranslator.app.update.ReleaseUpdateInfo
import java.io.File

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ScreenTranslatorTheme {
                MainScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val otaState by viewModel.otaState.collectAsStateWithLifecycle()

    var hasOverlayPermission by remember {
        mutableStateOf(Settings.canDrawOverlays(context))
    }
    var hasNotificationPermission by remember {
        mutableStateOf(checkNotificationPermission(context))
    }
    var hasRecordAudioPermission by remember {
        mutableStateOf(checkRecordAudioPermission(context))
    }
    var pendingInstallApkFile by remember {
        mutableStateOf<File?>(null)
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val file = pendingInstallApkFile
        if (file != null && file.exists() && viewModel.appUpdateManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = null
            viewModel.appUpdateManager.launchApkInstaller(file)
        }
    }

    val triggerApkInstall: (File) -> Unit = { apkFile ->
        if (viewModel.appUpdateManager.canRequestPackageInstalls()) {
            val launched = viewModel.appUpdateManager.launchApkInstaller(apkFile)
            if (!launched) {
                Toast.makeText(
                    context,
                    "Không thể mở trình cài đặt APK.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            pendingInstallApkFile = apkFile
            Toast.makeText(
                context,
                "Hãy bật \"Cho phép từ nguồn này\" (1 lần đầu) để cập nhật trực tiếp.",
                Toast.LENGTH_LONG
            ).show()
            unknownSourcesLauncher.launch(
                viewModel.appUpdateManager.createUnknownSourcesSettingsIntent()
            )
        }
    }

    // Tự động làm mới trạng thái quyền & danh sách gói ngôn ngữ đã tải khi quay lại ứng dụng
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                hasNotificationPermission = checkNotificationPermission(context)
                hasRecordAudioPermission = checkRecordAudioPermission(context)
                viewModel.refreshDownloadedModels()

                val pendingFile = pendingInstallApkFile
                if (pendingFile != null &&
                    pendingFile.exists() &&
                    viewModel.appUpdateManager.canRequestPackageInstalls()
                ) {
                    pendingInstallApkFile = null
                    viewModel.appUpdateManager.launchApkInstaller(pendingFile)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val overlaySettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted || checkNotificationPermission(context)
    }

    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasRecordAudioPermission = granted || checkRecordAudioPermission(context)
        if (!hasRecordAudioPermission) {
            Toast.makeText(
                context,
                "Cần quyền Micro để sử dụng chế độ Nghe phim (dịch giọng nói).",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // Launcher xin quyền chụp màn hình MediaProjection chuẩn Android 10–14+
    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ScreenTranslateService.startWithProjection(
                context = context,
                resultCode = result.resultCode,
                resultData = data
            )
            Toast.makeText(
                context,
                "Đã bật dịch màn hình! Hãy mở Phim hoặc Truyện tranh để dùng nút nổi.",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(
                context,
                "Bạn đã từ chối quyền chụp màn hình nên chưa thể bật dịch trực tiếp.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val openOverlayPermissionScreen = {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        overlaySettingsLauncher.launch(intent)
    }

    val requestStartService = {
        if (!Settings.canDrawOverlays(context)) {
            Toast.makeText(
                context,
                "Vui lòng cấp quyền \"Hiển thị trên ứng dụng khác\" trước.",
                Toast.LENGTH_LONG
            ).show()
            openOverlayPermissionScreen()
        } else if (uiState.translationMode == TranslationMode.AUDIO && !checkRecordAudioPermission(context)) {
            Toast.makeText(
                context,
                "Vui lòng cấp quyền Micro để ứng dụng nghe giọng nói trong phim.",
                Toast.LENGTH_LONG
            ).show()
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val projectionManager = context.getSystemService(MediaProjectionManager::class.java)
            mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Translate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Screen Translator",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) • On-device OTA",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 0. Thẻ kết nối cập nhật OTA trực tiếp từ GitHub Releases
            OtaUpdateCard(
                otaState = otaState,
                onCheckUpdates = { viewModel.checkForUpdates(silent = false) },
                onDownloadAndInstall = { info ->
                    viewModel.startUpdateDownload(info, onReadyToInstall = triggerApkInstall)
                },
                onInstallReadyFile = triggerApkInstall
            )

            // 1. Thẻ trạng thái Service thời gian thực + Nút Bật/Tắt nhanh
            ServiceStatusBanner(uiState = uiState)

            ServiceActionButton(
                isServiceRunning = uiState.isServiceRunning,
                hasOverlayPermission = hasOverlayPermission,
                onStartClick = requestStartService,
                onStopClick = {
                    ScreenTranslateService.stop(context)
                }
            )

            // 2. Khu vực kiểm tra & cấp quyền hệ thống
            SectionHeader(title = "1. Quyền hệ thống bắt buộc")
            PermissionChecklistCard(
                hasOverlayPermission = hasOverlayPermission,
                hasNotificationPermission = hasNotificationPermission,
                hasRecordAudioPermission = hasRecordAudioPermission,
                onRequestOverlay = openOverlayPermissionScreen,
                onRequestNotification = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onRequestRecordAudio = {
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            )

            // 3. Khu vực chọn Chế độ dịch (Video vs Truyện tranh)
            SectionHeader(title = "2. Chế độ dịch chuyên biệt")
            TranslationModeSelector(
                selectedMode = uiState.translationMode,
                onSelectMode = viewModel::selectTranslationMode
            )

            // 4. Khu vực chọn Ngôn ngữ nguồn -> Ngôn ngữ đích (lấy động từ TranslateLanguage.getAllLanguages() + tìm kiếm)
            SectionHeader(title = "3. Cặp ngôn ngữ dịch (${uiState.allLanguages.size} ngôn ngữ ML Kit)")
            LanguagePairCard(
                sourceLanguage = uiState.sourceLanguage,
                targetLanguage = uiState.targetLanguage,
                recentPairs = uiState.recentPairs,
                downloadedModelCodes = uiState.downloadedModelCodes,
                onSelectSource = viewModel::selectSourceLanguage,
                onSelectTarget = viewModel::selectTargetLanguage,
                onSwap = viewModel::swapLanguages,
                onSelectRecentPair = viewModel::selectLanguagePair
            )

            // 5. Quản lý gói ngôn ngữ offline bằng RemoteModelManager
            SectionHeader(title = "4. Quản lý gói ngôn ngữ Offline")
            OfflineModelManagerCard(
                uiState = uiState,
                onRefresh = viewModel::refreshDownloadedModels,
                onDownload = viewModel::downloadOfflineModel,
                onDelete = viewModel::deleteOfflineModel
            )

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun OtaUpdateCard(
    otaState: OtaUpdateUiState,
    onCheckUpdates: () -> Unit,
    onDownloadAndInstall: (ReleaseUpdateInfo) -> Unit,
    onInstallReadyFile: (File) -> Unit
) {
    val isHighlight = otaState is OtaUpdateUiState.UpdateAvailable ||
        otaState is OtaUpdateUiState.Downloading ||
        otaState is OtaUpdateUiState.ReadyToInstall

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = if (isHighlight) 1.8.dp else 1.dp,
            color = if (isHighlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (isHighlight) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cập nhật ứng dụng từ xa (GitHub OTA)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold
                    )
                    val subtitle = when (otaState) {
                        OtaUpdateUiState.Idle ->
                            "Đang dùng v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
                        OtaUpdateUiState.Checking ->
                            "Đang kiểm tra bản cập nhật mới trên GitHub..."
                        is OtaUpdateUiState.UpToDate ->
                            "Bạn đang ở bản mới nhất: ${otaState.currentVersionText} ✓"
                        is OtaUpdateUiState.UpdateAvailable ->
                            "🎉 Đã có bản mới ${otaState.info.tagName} (${otaState.info.apkSizeMbText})"
                        is OtaUpdateUiState.Downloading ->
                            "Đang tải ${otaState.info.tagName}: ${otaState.progressPercent}% (${otaState.downloadedMb} / ${otaState.totalMb})"
                        is OtaUpdateUiState.ReadyToInstall ->
                            "Đã tải xong ${otaState.info.tagName}! Sẵn sàng cài đặt đè."
                        is OtaUpdateUiState.Error ->
                            otaState.message
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (otaState is OtaUpdateUiState.Error) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                if (otaState is OtaUpdateUiState.Idle ||
                    otaState is OtaUpdateUiState.UpToDate ||
                    otaState is OtaUpdateUiState.Error
                ) {
                    FilledTonalButton(
                        onClick = onCheckUpdates,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Kiểm tra", style = MaterialTheme.typography.labelMedium)
                    }
                } else if (otaState is OtaUpdateUiState.Checking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp
                    )
                }
            }

            when (otaState) {
                is OtaUpdateUiState.UpdateAvailable -> {
                    Text(
                        text = otaState.info.releaseNotes,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    Button(
                        onClick = { onDownloadAndInstall(otaState.info) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudDownload,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Tải & Cập nhật ngay (${otaState.info.apkSizeMbText})",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                is OtaUpdateUiState.Downloading -> {
                    LinearProgressIndicator(
                        progress = { (otaState.progressPercent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                }

                is OtaUpdateUiState.ReadyToInstall -> {
                    Button(
                        onClick = { onInstallReadyFile(otaState.apkFile) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Cài đặt bản ${otaState.info.tagName} ngay",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                else -> Unit
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun ServiceStatusBanner(uiState: MainUiState) {
    val activeColor = if (uiState.isServiceRunning) {
        Color(0xFF10B981)
    } else {
        MaterialTheme.colorScheme.outline
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (uiState.isServiceRunning) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(activeColor)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (uiState.isServiceRunning) {
                        "Dịch vụ nền đang chạy • Nút nổi đã sẵn sàng"
                    } else {
                        "Dịch vụ đang tắt"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${uiState.translationMode.displayNameVi} • ${uiState.sourceLanguage.displayNameVi} → ${uiState.targetLanguage.displayNameVi}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!uiState.statusMessage.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = uiState.statusMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionChecklistCard(
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasRecordAudioPermission: Boolean,
    onRequestOverlay: () -> Unit,
    onRequestNotification: () -> Unit,
    onRequestRecordAudio: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            PermissionRow(
                icon = Icons.Rounded.Layers,
                title = "Vẽ đè lên ứng dụng khác",
                subtitle = "Hiển thị nút điều khiển nổi, khung phụ đề ROI và lớp chữ dịch",
                isGranted = hasOverlayPermission,
                actionLabel = "Cấp quyền",
                onActionClick = onRequestOverlay
            )

            PermissionRow(
                icon = Icons.Rounded.Mic,
                title = "Thu âm / Micro (Cho chế độ Nghe phim)",
                subtitle = "Cho phép nghe giọng nói trực tiếp trong phim (kể cả khi đeo tai nghe) để dịch phụ đề",
                isGranted = hasRecordAudioPermission,
                actionLabel = "Cho phép",
                onActionClick = onRequestRecordAudio
            )

            PermissionRow(
                icon = Icons.Rounded.NotificationsActive,
                title = "Thông báo Foreground Service",
                subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "Giữ ứng dụng hoạt động ổn định trên Android 13–14+ và hỗ trợ tắt nhanh"
                } else {
                    "Được bật tự động trên phiên bản Android của bạn"
                },
                isGranted = hasNotificationPermission,
                actionLabel = "Cho phép",
                onActionClick = onRequestNotification
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ScreenShare,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Quyền chụp màn hình & âm thanh (MediaProjection)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Theo chuẩn bảo mật Android 14+, hệ thống hỏi xác nhận mỗi khi bấm \"Bắt đầu dịch màn hình\".",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isGranted: Boolean,
    actionLabel: String,
    onActionClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isGranted) Color(0xFF10B981) else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (isGranted) {
            StatusBadge(text = "Đã cấp", color = Color(0xFF10B981), showCheck = true)
        } else {
            FilledTonalButton(
                onClick = onActionClick,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = actionLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun StatusBadge(
    text: String,
    color: Color,
    showCheck: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.15f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showCheck) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = color,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun TranslationModeSelector(
    selectedMode: TranslationMode,
    onSelectMode: (TranslationMode) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ModeOptionCard(
            icon = Icons.Rounded.Mic,
            title = "Chế độ Nghe phim (Không cần phụ đề gốc)",
            description = "Tự động nghe giọng nói diễn viên trong phim (hỗ trợ Tiếng trong máy cho tai nghe & Micro loa ngoài) và dịch streaming thành phụ đề tốc độ cao.",
            selected = selectedMode == TranslationMode.AUDIO,
            onClick = { onSelectMode(TranslationMode.AUDIO) }
        )
        ModeOptionCard(
            icon = Icons.Rounded.Subtitles,
            title = "Chế độ Video (Dịch phụ đề có sẵn)",
            description = "Đặt khung ROI vào vùng phụ đề chữ có sẵn. Quét nhanh ~450ms/nhịp và vẽ chữ dịch đè khít lên chữ gốc với cỡ phông tương đương.",
            selected = selectedMode == TranslationMode.SUBTITLE,
            onClick = { onSelectMode(TranslationMode.SUBTITLE) }
        )
        ModeOptionCard(
            icon = Icons.AutoMirrored.Rounded.MenuBook,
            title = "Chế độ Truyện tranh (Comic Mode)",
            description = "Bấm \"Dịch trang này\" trên nút nổi để quét nhanh toàn màn hình, gom nhóm bóng thoại và vẽ đè chữ dịch đúng kích thước chữ gốc.",
            selected = selectedMode == TranslationMode.COMIC,
            onClick = { onSelectMode(TranslationMode.COMIC) }
        )
    }
}

@Composable
private fun ModeOptionCard(
    icon: ImageVector,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surface
    }

    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp, borderColor),
        colors = CardDefaults.outlinedCardColors(containerColor = containerColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun LanguagePairCard(
    sourceLanguage: LanguageOption,
    targetLanguage: LanguageOption,
    recentPairs: List<LanguagePair>,
    downloadedModelCodes: Set<String>,
    onSelectSource: (LanguageOption) -> Unit,
    onSelectTarget: (LanguageOption) -> Unit,
    onSwap: () -> Unit,
    onSelectRecentPair: (LanguagePair) -> Unit
) {
    var pickingSource by remember { mutableStateOf(false) }
    var pickingTarget by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LanguageSelectorButton(
                    label = "Ngôn ngữ nguồn (OCR)",
                    selected = sourceLanguage,
                    isDownloaded = downloadedModelCodes.contains(sourceLanguage.code),
                    onClick = { pickingSource = true },
                    modifier = Modifier.weight(1f)
                )

                FilledTonalIconButton(
                    onClick = onSwap,
                    modifier = Modifier.padding(top = 14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = "Đảo chiều ngôn ngữ"
                    )
                }

                LanguageSelectorButton(
                    label = "Ngôn ngữ đích",
                    selected = targetLanguage,
                    isDownloaded = downloadedModelCodes.contains(targetLanguage.code),
                    onClick = { pickingTarget = true },
                    modifier = Modifier.weight(1f)
                )
            }

            if (recentPairs.isNotEmpty()) {
                val activePair = LanguagePair(sourceLanguage.code, targetLanguage.code)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Chọn nhanh 5 cặp ngôn ngữ gần nhất:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        recentPairs.take(5).forEach { pair ->
                            FilterChip(
                                selected = pair == activePair,
                                onClick = { onSelectRecentPair(pair) },
                                label = {
                                    Text(
                                        text = pair.shortLabel,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            )
                        }
                    }
                }
            }

            Text(
                text = "Bộ nhận diện OCR đang kích hoạt: ML Kit v2 (${sourceLanguage.ocrScript.badgeLabel}) • Tự động tải gói dịch nếu chưa có trên máy.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (pickingSource) {
        SearchableLanguagePickerDialog(
            dialogTitle = "Chọn ngôn ngữ nguồn (OCR)",
            selectedCode = sourceLanguage.code,
            downloadedModelCodes = downloadedModelCodes,
            showOcrScriptBadge = true,
            onDismiss = { pickingSource = false },
            onSelectLanguage = {
                pickingSource = false
                onSelectSource(it)
            }
        )
    }

    if (pickingTarget) {
        SearchableLanguagePickerDialog(
            dialogTitle = "Chọn ngôn ngữ đích (${LanguageCatalog.allLanguages.size} ngôn ngữ)",
            selectedCode = targetLanguage.code,
            downloadedModelCodes = downloadedModelCodes,
            showOcrScriptBadge = false,
            onDismiss = { pickingTarget = false },
            onSelectLanguage = {
                pickingTarget = false
                onSelectTarget(it)
            }
        )
    }
}

@Composable
private fun LanguageSelectorButton(
    label: String,
    selected: LanguageOption,
    isDownloaded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        OutlinedCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick),
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selected.displayNameVi,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isDownloaded) "${selected.shortCode} • Đã tải" else "${selected.shortCode} • Chưa tải",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isDownloaded) Color(0xFF10B981) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ArrowDropDown,
                    contentDescription = null
                )
            }
        }
    }
}

@Composable
private fun SearchableLanguagePickerDialog(
    dialogTitle: String,
    selectedCode: String,
    downloadedModelCodes: Set<String>,
    showOcrScriptBadge: Boolean,
    onDismiss: () -> Unit,
    onSelectLanguage: (LanguageOption) -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val filteredLanguages = remember(searchQuery) {
        LanguageCatalog.search(searchQuery)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = dialogTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    placeholder = { Text("Tìm ngôn ngữ (VD: Việt, Nhật, Anh, Pháp...)") },
                    leadingIcon = {
                        Icon(imageVector = Icons.Rounded.Search, contentDescription = null)
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(imageVector = Icons.Rounded.Clear, contentDescription = "Xóa")
                            }
                        }
                    }
                )

                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    items(
                        items = filteredLanguages,
                        key = { it.code }
                    ) { lang ->
                        val isSelected = lang.code == selectedCode
                        val isDownloaded = downloadedModelCodes.contains(lang.code)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable { onSelectLanguage(lang) }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = lang.displayNameVi,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                                val subInfo = buildString {
                                    append("${lang.nativeName} (${lang.shortCode})")
                                    if (showOcrScriptBadge) {
                                        append(" • OCR: ${lang.ocrScript.badgeLabel}")
                                    }
                                }
                                Text(
                                    text = subInfo,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (isDownloaded) {
                                StatusBadge(text = "Đã tải", color = Color(0xFF10B981))
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng")
            }
        }
    )
}

@Composable
private fun OfflineModelManagerCard(
    uiState: MainUiState,
    onRefresh: () -> Unit,
    onDownload: (LanguageOption) -> Unit,
    onDelete: (LanguageOption) -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showAllLanguages by rememberSaveable { mutableStateOf(false) }

    val displayedLanguages = remember(
        searchQuery,
        showAllLanguages,
        uiState.sourceLanguage.code,
        uiState.targetLanguage.code,
        uiState.downloadedModelCodes,
        uiState.downloadingModelCodes
    ) {
        val base = LanguageCatalog.search(searchQuery)
        if (searchQuery.isNotBlank() || showAllLanguages) {
            base
        } else {
            val pinnedCodes = setOf(
                uiState.sourceLanguage.code,
                uiState.targetLanguage.code,
                "vi",
                "en",
                "ja",
                "ko",
                "zh"
            ) + uiState.downloadedModelCodes + uiState.downloadingModelCodes
            base.filter { pinnedCodes.contains(it.code) }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Đã tải trên thiết bị: ${uiState.downloadedModelCodes.size} gói",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Mỗi gói ~30 MB • Tải sẵn giúp dịch tức thì không cần Internet",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRefresh) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Làm mới danh sách gói"
                    )
                }
            }

            if (!uiState.modelFeedbackMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                ) {
                    Text(
                        text = uiState.modelFeedbackMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("Tìm gói ngôn ngữ để tải / xóa...") },
                leadingIcon = {
                    Icon(imageVector = Icons.Rounded.Search, contentDescription = null)
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(imageVector = Icons.Rounded.Clear, contentDescription = "Xóa")
                        }
                    }
                }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !showAllLanguages && searchQuery.isBlank(),
                    onClick = { showAllLanguages = false },
                    label = { Text("Phổ biến & Đã tải") }
                )
                FilterChip(
                    selected = showAllLanguages || searchQuery.isNotBlank(),
                    onClick = { showAllLanguages = true },
                    label = { Text("Tất cả (${uiState.allLanguages.size})") }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                displayedLanguages.forEach { lang ->
                    val status = uiState.getModelStatus(lang.code)
                    OfflineModelRow(
                        language = lang,
                        status = status,
                        isCurrentlyUsed = lang.code == uiState.sourceLanguage.code ||
                            lang.code == uiState.targetLanguage.code,
                        onDownload = { onDownload(lang) },
                        onDelete = { onDelete(lang) }
                    )
                }
            }
        }
    }
}

@Composable
private fun OfflineModelRow(
    language: LanguageOption,
    status: OfflineModelStatus,
    isCurrentlyUsed: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = language.displayNameVi,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (isCurrentlyUsed) {
                        Spacer(modifier = Modifier.width(6.dp))
                        StatusBadge(
                            text = "Đang chọn",
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                val statusLabel = when (status) {
                    OfflineModelStatus.DOWNLOADED -> "Trạng thái: Đã tải"
                    OfflineModelStatus.DOWNLOADING -> "Trạng thái: Đang tải..."
                    OfflineModelStatus.NOT_DOWNLOADED -> "Trạng thái: Chưa tải"
                }
                val statusColor = when (status) {
                    OfflineModelStatus.DOWNLOADED -> Color(0xFF10B981)
                    OfflineModelStatus.DOWNLOADING -> MaterialTheme.colorScheme.primary
                    OfflineModelStatus.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = "${language.nativeName} (${language.shortCode}) • $statusLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            when (status) {
                OfflineModelStatus.DOWNLOADING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Đang tải",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                OfflineModelStatus.DOWNLOADED -> {
                    OutlinedButton(
                        onClick = onDelete,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Xóa", style = MaterialTheme.typography.labelMedium)
                    }
                }

                OfflineModelStatus.NOT_DOWNLOADED -> {
                    FilledTonalButton(
                        onClick = onDownload,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudDownload,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Tải về", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceActionButton(
    isServiceRunning: Boolean,
    hasOverlayPermission: Boolean,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit
) {
    if (isServiceRunning) {
        Button(
            onClick = onStopClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            )
        ) {
            Icon(imageVector = Icons.Rounded.Stop, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Dừng dịch vụ dịch màn hình",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }
    } else {
        Button(
            onClick = onStartClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(imageVector = Icons.Rounded.PlayArrow, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (hasOverlayPermission) {
                    "Bắt đầu dịch màn hình"
                } else {
                    "Cấp quyền Vẽ đè để bắt đầu"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun checkRecordAudioPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
}
