package com.sjtu.classmic.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sjtu.classmic.MainActivity
import com.sjtu.classmic.R
import com.sjtu.classmic.audio.AudioRepository
import com.sjtu.classmic.audio.WavFileWriter
import com.sjtu.classmic.dsp.DualTrackDspPipeline
import com.sjtu.classmic.model.AsrHighPassOption
import com.sjtu.classmic.model.AudioMeters
import com.sjtu.classmic.model.AudioSourceOption
import com.sjtu.classmic.model.DenoiseStrength
import com.sjtu.classmic.model.DevicePreset
import com.sjtu.classmic.model.MicDirectionOption
import com.sjtu.classmic.model.RecordingConfig
import com.sjtu.classmic.model.RecordingMode
import com.sjtu.classmic.model.RecordingRuntimeState
import com.sjtu.classmic.model.SampleRateOption
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 14+ (minSdk 34, 兼容 Android 17) 前台麦克风录音服务。
 * 支持锁屏及切后台持续录音、AudioFocus 与输入设备切换监听、麦克风指向性设定、双轨实时 DSP 写入与通知栏停止按钮。
 */
class ClassMicRecordingService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ClassMicRecordingService = this@ClassMicRecordingService
    }

    private val binder = LocalBinder()

    private val _runtimeState = MutableStateFlow(RecordingRuntimeState())
    val runtimeState: StateFlow<RecordingRuntimeState> = _runtimeState.asStateFlow()

    private val _sessionSavedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val sessionSavedEvents: SharedFlow<Unit> = _sessionSavedEvents.asSharedFlow()

    private lateinit var audioManager: AudioManager
    private lateinit var repository: AudioRepository
    private val mainHandler = Handler(Looper.getMainLooper())

    private val isRecordingFlag = AtomicBoolean(false)
    private var recordingThread: Thread? = null
    private var activePipeline: DualTrackDspPipeline? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var activeDeviceCallback: AudioDeviceCallback? = null
    private var currentConfig = RecordingConfig.fromDetectedDevice()

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        repository = AudioRepository(applicationContext)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORDING -> {
                val courseTitle = intent.getStringExtra(EXTRA_COURSE_TITLE) ?: "未命名课程"
                val presetName = intent.getStringExtra(EXTRA_DEVICE_PRESET)
                val sourceName = intent.getStringExtra(EXTRA_AUDIO_SOURCE)
                val directionName = intent.getStringExtra(EXTRA_MIC_DIRECTION)
                val highPassName = intent.getStringExtra(EXTRA_ASR_HIGH_PASS)
                val sampleRateHz = intent.getIntExtra(EXTRA_SAMPLE_RATE, SampleRateOption.RATE_48000.hz)
                val modeName = intent.getStringExtra(EXTRA_RECORDING_MODE)
                val strengthName = intent.getStringExtra(EXTRA_DENOISE_STRENGTH)

                val config = RecordingConfig(
                    courseTitle = courseTitle,
                    devicePreset = DevicePreset.entries.firstOrNull { it.name == presetName }
                        ?: DevicePreset.detectCurrentDevice(),
                    audioSource = AudioSourceOption.entries.firstOrNull { it.name == sourceName }
                        ?: AudioSourceOption.CAMCORDER,
                    micDirection = MicDirectionOption.entries.firstOrNull { it.name == directionName }
                        ?: MicDirectionOption.AWAY_FROM_USER,
                    asrHighPass = AsrHighPassOption.entries.firstOrNull { it.name == highPassName }
                        ?: AsrHighPassOption.STANDARD_100_HZ,
                    sampleRate = SampleRateOption.entries.firstOrNull { it.hz == sampleRateHz }
                        ?: SampleRateOption.RATE_48000,
                    recordingMode = RecordingMode.entries.firstOrNull { it.name == modeName }
                        ?: RecordingMode.DUAL_TRACK,
                    denoiseStrength = DenoiseStrength.entries.firstOrNull { it.name == strengthName }
                        ?: DenoiseStrength.STANDARD
                )
                startRecording(config)
            }
            ACTION_STOP_RECORDING -> {
                stopRecording()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        unregisterDeviceCallback()
        super.onDestroy()
    }

    fun updateDenoiseStrength(strength: DenoiseStrength) {
        currentConfig = currentConfig.copy(denoiseStrength = strength)
        activePipeline?.setDenoiseStrength(strength)
    }

    fun startRecording(config: RecordingConfig) {
        if (isRecordingFlag.get()) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _runtimeState.value = RecordingRuntimeState(
                isRecording = false,
                errorMessage = "缺少麦克风录音权限，无法启动录音"
            )
            stopSelf()
            return
        }

        currentConfig = config
        val notification = buildNotification(
            courseName = config.courseTitle,
            elapsedMillis = 0L,
            modeLabel = config.recordingMode.displayName
        )

        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        requestAudioFocus()
        registerDeviceCallback()

        isRecordingFlag.set(true)
        val thread = Thread({ runCaptureLoop(config) }, "ClassMic-AudioCapture")
        recordingThread = thread
        thread.start()
    }

    fun stopRecording() {
        if (!isRecordingFlag.getAndSet(false)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        try {
            recordingThread?.join(2000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            recordingThread = null
            activePipeline = null
            abandonAudioFocus()
            unregisterDeviceCallback()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun runCaptureLoop(config: RecordingConfig) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val sampleRate = config.sampleRate.hz
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minBufBytes = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            postFailure("设备不支持采样率 $sampleRate Hz 录音")
            return
        }

        // 2048 采样点（4096 字节）块大小，恰为 256 步长的 8 倍，保证实时响应与 OLA 对齐
        val readSamples = 2048
        val bufferBytes = maxOf(minBufBytes * 2, readSamples * 2 * 2)

        val (audioRecord, actualSource, fallbackMsg) = createAudioRecordWithFallback(
            preferred = config.audioSource,
            sampleRate = sampleRate,
            channelConfig = channelConfig,
            encoding = encoding,
            bufferSizeInBytes = bufferBytes
        )

        if (audioRecord == null) {
            postFailure("无法初始化 AudioRecord，请检查麦克风是否被其他应用占用")
            return
        }

        val directionNote = applyMicrophoneDirectionSafely(audioRecord, config.micDirection)

        val sessionPrefix = repository.createSessionPrefix(config.courseTitle)
        var asrWriter: WavFileWriter? = null
        var cleanWriter: WavFileWriter? = null
        val pipeline = DualTrackDspPipeline(
            sampleRate = sampleRate,
            initialStrength = config.denoiseStrength,
            asrHighPassHz = config.asrHighPass.cutoffHz
        )
        activePipeline = pipeline

        try {
            if (config.recordingMode.includesAsrRaw) {
                asrWriter = WavFileWriter(
                    file = repository.buildAsrRawFile(sessionPrefix),
                    sampleRate = sampleRate
                )
            }
            if (config.recordingMode.includesCleanListen) {
                cleanWriter = WavFileWriter(
                    file = repository.buildCleanListenFile(sessionPrefix),
                    sampleRate = sampleRate
                )
            }

            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                postFailure("麦克风启动失败，可能正被通话或语音助手占用")
                return
            }

            val deviceLabel = resolveInputDeviceLabel(audioRecord.routedDevice)
            val pcmBuffer = ShortArray(readSamples)
            var lastUiEmitMs = 0L
            var lastNotificationMs = 0L
            var totalSamplesCaptured = 0L

            _runtimeState.value = RecordingRuntimeState(
                isRecording = true,
                elapsedMillis = 0L,
                writtenBytes = 0L,
                activeSourceLabel = "${actualSource.displayName} · $deviceLabel",
                directionStatusNote = directionNote,
                fallbackNotice = fallbackMsg
            )

            while (isRecordingFlag.get()) {
                val readCount = audioRecord.read(pcmBuffer, 0, readSamples, AudioRecord.READ_BLOCKING)
                if (readCount < 0) {
                    postFailure("音频采集异常中断（错误码 $readCount），已保存已录制片段")
                    break
                }
                if (readCount == 0) continue

                totalSamplesCaptured += readCount
                val processed = pipeline.processBlock(pcmBuffer, readCount, config.recordingMode)

                processed.asrPcm?.let { asrWriter?.writeSamples(it, processed.sampleCount) }
                processed.cleanPcm?.let { cleanWriter?.writeSamples(it, processed.sampleCount) }

                val now = System.currentTimeMillis()
                val elapsedMs = (totalSamplesCaptured * 1000L) / sampleRate
                val totalWritten = (asrWriter?.totalDataBytes ?: 0L) + (cleanWriter?.totalDataBytes ?: 0L)

                if (now - lastUiEmitMs >= 80L) {
                    lastUiEmitMs = now
                    val routedName = resolveInputDeviceLabel(audioRecord.routedDevice)
                    _runtimeState.value = RecordingRuntimeState(
                        isRecording = true,
                        elapsedMillis = elapsedMs,
                        writtenBytes = totalWritten,
                        activeSourceLabel = "${actualSource.displayName} · $routedName",
                        directionStatusNote = directionNote,
                        fallbackNotice = fallbackMsg,
                        meters = processed.meters
                    )
                }

                if (now - lastNotificationMs >= 1000L) {
                    lastNotificationMs = now
                    updateNotification(
                        courseName = config.courseTitle,
                        elapsedMillis = elapsedMs,
                        modeLabel = config.recordingMode.displayName
                    )
                }
            }
        } catch (t: Throwable) {
            postFailure("录音过程发生异常：${t.message ?: "未知错误"}")
        } finally {
            isRecordingFlag.set(false)
            runCatching {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            }
            runCatching { audioRecord.release() }
            runCatching { asrWriter?.close() }
            runCatching { cleanWriter?.close() }

            val currentError = _runtimeState.value.errorMessage
            _runtimeState.value = RecordingRuntimeState(
                isRecording = false,
                elapsedMillis = 0L,
                writtenBytes = 0L,
                meters = AudioMeters(),
                errorMessage = currentError
            )
            _sessionSavedEvents.tryEmit(Unit)
        }
    }

    private fun applyMicrophoneDirectionSafely(
        audioRecord: AudioRecord,
        option: MicDirectionOption
    ): String {
        return runCatching {
            val applied = audioRecord.setPreferredMicrophoneDirection(option.androidDirection)
            if (applied) {
                "麦指向：${option.displayName}（硬件已生效）"
            } else {
                "麦指向：${option.displayName}（当前 ROM 使用默认拾音阵）"
            }
        }.getOrElse {
            "麦指向：当前设备不支持定向控制，使用默认拾音阵"
        }
    }

    @Suppress("MissingPermission")
    private fun createAudioRecordWithFallback(
        preferred: AudioSourceOption,
        sampleRate: Int,
        channelConfig: Int,
        encoding: Int,
        bufferSizeInBytes: Int
    ): Triple<AudioRecord?, AudioSourceOption, String?> {
        val primary = buildSingleAudioRecord(
            preferred.androidSource,
            sampleRate,
            channelConfig,
            encoding,
            bufferSizeInBytes
        )
        if (primary != null) {
            return Triple(primary, preferred, null)
        }

        if (preferred != AudioSourceOption.CAMCORDER) {
            val fallback = buildSingleAudioRecord(
                AudioSourceOption.CAMCORDER.androidSource,
                sampleRate,
                channelConfig,
                encoding,
                bufferSizeInBytes
            )
            if (fallback != null) {
                return Triple(
                    fallback,
                    AudioSourceOption.CAMCORDER,
                    "当前设备暂不支持 ${preferred.displayName}，已自动切换至 CAMCORDER"
                )
            }
        }
        return Triple(null, preferred, null)
    }

    @Suppress("MissingPermission")
    private fun buildSingleAudioRecord(
        source: Int,
        sampleRate: Int,
        channelConfig: Int,
        encoding: Int,
        bufferSizeInBytes: Int
    ): AudioRecord? {
        return try {
            val record = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(bufferSizeInBytes)
                .build()

            if (record.state == AudioRecord.STATE_INITIALIZED) {
                record
            } else {
                record.release()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun postFailure(message: String) {
        isRecordingFlag.set(false)
        activePipeline = null
        _runtimeState.value = _runtimeState.value.copy(
            isRecording = false,
            errorMessage = message
        )
        mainHandler.post {
            abandonAudioFocus()
            unregisterDeviceCallback()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun requestAudioFocus() {
        val focusAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(focusAttrs)
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    stopRecording()
                }
            }
            .build()
        audioFocusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { req ->
            audioManager.abandonAudioFocusRequest(req)
        }
        audioFocusRequest = null
    }

    private fun registerDeviceCallback() {
        if (activeDeviceCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                refreshDeviceHint()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                refreshDeviceHint()
            }
        }
        activeDeviceCallback = callback
        audioManager.registerAudioDeviceCallback(callback, mainHandler)
    }

    private fun unregisterDeviceCallback() {
        activeDeviceCallback?.let {
            audioManager.unregisterAudioDeviceCallback(it)
        }
        activeDeviceCallback = null
    }

    private fun refreshDeviceHint() {
        if (!isRecordingFlag.get()) return
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val external = inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        val label = resolveInputDeviceLabel(external ?: inputs.firstOrNull())
        _runtimeState.value = _runtimeState.value.copy(
            activeSourceLabel = "${currentConfig.audioSource.displayName} · $label"
        )
    }

    private fun resolveInputDeviceLabel(device: AudioDeviceInfo?): String {
        if (device == null) return "内置麦克风"
        return when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "机身内置麦"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET ->
                device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB 外接麦"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙麦克风"
            else -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "系统音频输入"
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(courseName: String, elapsedMillis: Long, modeLabel: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(courseName, elapsedMillis, modeLabel))
    }

    private fun buildNotification(
        courseName: String,
        elapsedMillis: Long,
        modeLabel: String
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ClassMicRecordingService::class.java).apply {
            action = ACTION_STOP_RECORDING
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val formattedTime = formatDuration(elapsedMillis)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_notification)
            .setContentTitle("正在录音：$courseName")
            .setContentText("$modeLabel · 已录制 $formattedTime")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "停止录制", stopPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "classmic_recording_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START_RECORDING = "com.sjtu.classmic.action.START"
        const val ACTION_STOP_RECORDING = "com.sjtu.classmic.action.STOP"

        const val EXTRA_COURSE_TITLE = "extra_course_title"
        const val EXTRA_DEVICE_PRESET = "extra_device_preset"
        const val EXTRA_AUDIO_SOURCE = "extra_audio_source"
        const val EXTRA_MIC_DIRECTION = "extra_mic_direction"
        const val EXTRA_ASR_HIGH_PASS = "extra_asr_high_pass"
        const val EXTRA_SAMPLE_RATE = "extra_sample_rate"
        const val EXTRA_RECORDING_MODE = "extra_recording_mode"
        const val EXTRA_DENOISE_STRENGTH = "extra_denoise_strength"

        fun createStartIntent(context: Context, config: RecordingConfig): Intent {
            return Intent(context, ClassMicRecordingService::class.java).apply {
                action = ACTION_START_RECORDING
                putExtra(EXTRA_COURSE_TITLE, config.courseTitle)
                putExtra(EXTRA_DEVICE_PRESET, config.devicePreset.name)
                putExtra(EXTRA_AUDIO_SOURCE, config.audioSource.name)
                putExtra(EXTRA_MIC_DIRECTION, config.micDirection.name)
                putExtra(EXTRA_ASR_HIGH_PASS, config.asrHighPass.name)
                putExtra(EXTRA_SAMPLE_RATE, config.sampleRate.hz)
                putExtra(EXTRA_RECORDING_MODE, config.recordingMode.name)
                putExtra(EXTRA_DENOISE_STRENGTH, config.denoiseStrength.name)
            }
        }

        fun formatDuration(millis: Long): String {
            val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        }
    }
}
