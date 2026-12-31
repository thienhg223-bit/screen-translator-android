package com.screentranslator.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.screentranslator.app.model.AudioCaptureSource
import com.screentranslator.app.model.LanguageCatalog
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bộ nghe giọng nói thời gian thực tốc độ cao dành cho xem phim (Live Voice Subtitle):
 * - Hỗ trợ 2 nguồn âm thanh:
 *   1) INTERNAL_PLAYBACK (Android 13+): Thu trực tiếp âm thanh bên trong phim qua AudioPlaybackCapture
 *      và đẩy luồng PCM 16kHz vào SpeechRecognizer bằng EXTRA_AUDIO_SOURCE (xem phim đeo tai nghe vẫn dịch mượt).
 *   2) MICROPHONE: Thu qua Micro loa ngoài (tương thích Android 8–15 & mọi ứng dụng kể cả app DRM).
 * - Trả kết quả từng cụm từ ngay khi diễn viên đang nói (onPartialResults) giúp độ trễ chỉ ~0.3–0.6 giây.
 * - Tự động nối tiếp phiên nghe liên tục xuyên suốt bộ phim, tự động chuyển sang Micro nếu máy không hỗ trợ thu nội bộ.
 */
class LiveAudioSpeechManager(
    private val context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onTranscriptUpdated(text: String, isFinal: Boolean)
        fun onStatusChanged(message: String?)
        fun onFallbackToMicrophone(reason: String)
        fun onFatalError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isListeningActive = AtomicBoolean(false)

    private var speechRecognizer: SpeechRecognizer? = null
    private var currentLangCode: String = "en"
    private var currentSource: AudioCaptureSource = AudioCaptureSource.MICROPHONE
    private var activeMediaProjection: MediaProjection? = null

    // Tài nguyên luồng thu âm nội bộ (AudioPlaybackCapture -> Pipe -> SpeechRecognizer)
    private var internalAudioRecord: AudioRecord? = null
    private var pipeReadFd: ParcelFileDescriptor? = null
    private var pipeWriteFd: ParcelFileDescriptor? = null
    private var audioPumpThread: Thread? = null
    private val audioPumpRunning = AtomicBoolean(false)

    private var consecutiveInternalAudioErrors = 0

    private val restartRunnable = Runnable {
        if (isListeningActive.get()) {
            beginRecognitionSessionOnMain()
        }
    }

    fun start(
        sourceLangCode: String,
        captureSource: AudioCaptureSource,
        mediaProjection: MediaProjection?
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            callbacks.onFatalError("Cần cấp quyền Micro (RECORD_AUDIO) trong màn hình chính để nghe phim.")
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            callbacks.onFatalError("Thiết bị chưa bật dịch vụ Nhận diện giọng nói Google.")
            return
        }

        currentLangCode = sourceLangCode
        activeMediaProjection = mediaProjection
        consecutiveInternalAudioErrors = 0

        currentSource = if (captureSource == AudioCaptureSource.INTERNAL_PLAYBACK &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || mediaProjection == null)
        ) {
            callbacks.onFallbackToMicrophone("Thiết bị dưới Android 13, tự chuyển sang Micro loa ngoài.")
            AudioCaptureSource.MICROPHONE
        } else {
            captureSource
        }

        isListeningActive.set(true)
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            beginRecognitionSessionOnMain()
        }
    }

    fun updateConfig(
        sourceLangCode: String,
        captureSource: AudioCaptureSource,
        mediaProjection: MediaProjection?
    ) {
        val effectiveSource = if (captureSource == AudioCaptureSource.INTERNAL_PLAYBACK &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || mediaProjection == null)
        ) {
            AudioCaptureSource.MICROPHONE
        } else {
            captureSource
        }

        val changed = currentLangCode != sourceLangCode || currentSource != effectiveSource
        currentLangCode = sourceLangCode
        currentSource = effectiveSource
        activeMediaProjection = mediaProjection

        if (changed && isListeningActive.get()) {
            consecutiveInternalAudioErrors = 0
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.post {
                stopCurrentSessionInternal()
                beginRecognitionSessionOnMain()
            }
        }
    }

    fun stop() {
        isListeningActive.set(false)
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            stopCurrentSessionInternal()
        }
    }

    fun release() {
        stop()
        activeMediaProjection = null
    }

    private fun beginRecognitionSessionOnMain() {
        if (!isListeningActive.get()) return
        stopCurrentSessionInternal()

        val recognizer = createSpeechRecognizerSafely()
        if (recognizer == null) {
            isListeningActive.set(false)
            callbacks.onFatalError("Không thể khởi tạo SpeechRecognizer trên thiết bị này.")
            return
        }
        speechRecognizer = recognizer

        val speechLocale = LanguageCatalog.resolveSpeechLocaleTag(currentLangCode)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, speechLocale)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
        }

        if (currentSource == AudioCaptureSource.INTERNAL_PLAYBACK &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            val projection = activeMediaProjection
            val audioPipeFd = if (projection != null) startInternalAudioPlaybackPipe(projection) else null
            if (audioPipeFd != null) {
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioPipeFd)
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE_HZ)
            } else {
                // Không mở được luồng âm thanh nội bộ -> tự động chuyển sang Micro
                currentSource = AudioCaptureSource.MICROPHONE
                callbacks.onFallbackToMicrophone("Chuyển sang Micro (loa ngoài) để nghe tiếng phim.")
            }
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                val srcLabel = if (currentSource == AudioCaptureSource.INTERNAL_PLAYBACK) {
                    "🎧 Đang nghe tiếng phim..."
                } else {
                    "🎤 Đang nghe qua Micro..."
                }
                callbacks.onStatusChanged(srcLabel)
            }

            override fun onBeginningOfSpeech() {
                consecutiveInternalAudioErrors = 0
                callbacks.onStatusChanged(null)
            }

            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isListeningActive.get()) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    consecutiveInternalAudioErrors = 0
                    callbacks.onStatusChanged(null)
                    callbacks.onTranscriptUpdated(text, isFinal = false)
                }
            }

            override fun onResults(results: Bundle?) {
                if (!isListeningActive.get()) return
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    consecutiveInternalAudioErrors = 0
                    callbacks.onTranscriptUpdated(text, isFinal = true)
                }
                scheduleNextListeningCycle(RESTART_DELAY_NORMAL_MS)
            }

            override fun onError(error: Int) {
                if (!isListeningActive.get()) return
                Log.d(TAG, "SpeechRecognizer onError code=$error source=$currentSource")

                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    isListeningActive.set(false)
                    callbacks.onFatalError("Thiếu quyền Micro. Hãy cấp quyền Micro trong màn hình chính.")
                    return
                }

                // Nếu thiết bị / ROM không hỗ trợ EXTRA_AUDIO_SOURCE khi thu tiếng trong máy -> tự chuyển Micro
                if (currentSource == AudioCaptureSource.INTERNAL_PLAYBACK &&
                    (error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                ) {
                    consecutiveInternalAudioErrors++
                    if (consecutiveInternalAudioErrors >= 2) {
                        currentSource = AudioCaptureSource.MICROPHONE
                        callbacks.onFallbackToMicrophone("Máy/app không hỗ trợ thu nội bộ → tự chuyển sang Micro.")
                        scheduleNextListeningCycle(RESTART_DELAY_ERROR_MS)
                        return
                    }
                }

                val delayMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RESTART_DELAY_NORMAL_MS
                    else -> RESTART_DELAY_ERROR_MS
                }
                scheduleNextListeningCycle(delayMs)
            }
        })

        try {
            recognizer.startListening(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "Lỗi khi gọi startListening", t)
            if (currentSource == AudioCaptureSource.INTERNAL_PLAYBACK) {
                currentSource = AudioCaptureSource.MICROPHONE
                callbacks.onFallbackToMicrophone("Tự chuyển sang Micro (loa ngoài).")
                scheduleNextListeningCycle(RESTART_DELAY_ERROR_MS)
            } else {
                scheduleNextListeningCycle(RESTART_DELAY_ERROR_MS)
            }
        }
    }

    private fun createSpeechRecognizerSafely(): SpeechRecognizer? {
        return runCatching {
            SpeechRecognizer.createSpeechRecognizer(context)
        }.onFailure { e ->
            Log.e(TAG, "Không thể tạo SpeechRecognizer", e)
        }.getOrNull()
    }

    /**
     * Khởi tạo AudioPlaybackCapture (Android 10+/13+) đọc âm thanh media nội bộ của phim
     * và bơm luồng PCM 16kHz sang ParcelFileDescriptor pipe cho SpeechRecognizer.
     */
    @SuppressLint("MissingPermission")
    private fun startInternalAudioPlaybackPipe(mediaProjection: MediaProjection): ParcelFileDescriptor? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        return try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return null
            }

            val pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]

            internalAudioRecord = record
            pipeReadFd = readEnd
            pipeWriteFd = writeEnd
            audioPumpRunning.set(true)

            record.startRecording()

            val pumpThread = Thread({
                val buffer = ByteArray(2048)
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                        while (audioPumpRunning.get() && !Thread.currentThread().isInterrupted) {
                            val readBytes = record.read(buffer, 0, buffer.size)
                            if (readBytes > 0) {
                                out.write(buffer, 0, readBytes)
                            } else if (readBytes < 0) {
                                break
                            }
                        }
                    }
                } catch (_: IOException) {
                    // Pipe đã được đóng khi kết thúc câu hoặc dừng phiên nghe
                } catch (t: Throwable) {
                    Log.w(TAG, "Luồng bơm âm thanh nội bộ kết thúc: ${t.message}")
                }
            }, "InternalAudioPumpThread").apply {
                isDaemon = true
                start()
            }
            audioPumpThread = pumpThread

            readEnd
        } catch (t: Throwable) {
            Log.e(TAG, "Không thể mở AudioPlaybackCapture", t)
            stopInternalAudioPipe()
            null
        }
    }

    private fun stopInternalAudioPipe() {
        audioPumpRunning.set(false)

        val record = internalAudioRecord
        internalAudioRecord = null
        if (record != null) {
            runCatching { record.stop() }
            runCatching { record.release() }
        }

        val thread = audioPumpThread
        audioPumpThread = null
        runCatching { thread?.interrupt() }

        val writeFd = pipeWriteFd
        pipeWriteFd = null
        runCatching { writeFd?.close() }

        val readFd = pipeReadFd
        pipeReadFd = null
        runCatching { readFd?.close() }
    }

    private fun stopCurrentSessionInternal() {
        stopInternalAudioPipe()

        val recognizer = speechRecognizer
        speechRecognizer = null
        if (recognizer != null) {
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
    }

    private fun scheduleNextListeningCycle(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (isListeningActive.get()) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    companion object {
        private const val TAG = "LiveAudioSpeechManager"
        private const val SAMPLE_RATE_HZ = 16000
        private const val RESTART_DELAY_NORMAL_MS = 120L
        private const val RESTART_DELAY_ERROR_MS = 450L
    }
}
