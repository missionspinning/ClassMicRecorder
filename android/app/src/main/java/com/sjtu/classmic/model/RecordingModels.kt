package com.sjtu.classmic.model

import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.os.Build
import java.io.File

/**
 * 针对 Sony Xperia 1 IV 与 Samsung Galaxy Tab S10+ 的硬件预设。
 */
enum class DevicePreset(
    val displayName: String,
    val subtitle: String,
    val recommendedSource: AudioSourceOption,
    val recommendedAsrHighPass: AsrHighPassOption,
    val recommendedMicDirection: MicDirectionOption
) {
    SONY_XPERIA_1_IV(
        displayName = "Xperia 1 IV 远场预设",
        subtitle = "针对 Sony Xperia 1 IV：CAMCORDER 远场 + 100 Hz 标准高通 + 朝向讲台",
        recommendedSource = AudioSourceOption.CAMCORDER,
        recommendedAsrHighPass = AsrHighPassOption.STANDARD_100_HZ,
        recommendedMicDirection = MicDirectionOption.AWAY_FROM_USER
    ),
    SAMSUNG_TAB_S10_PLUS(
        displayName = "Galaxy Tab S10+ 贴桌预设",
        subtitle = "针对 12.4 英寸大屏平板：CAMCORDER + 140 Hz 抗桌震手写笔敲击高通",
        recommendedSource = AudioSourceOption.CAMCORDER,
        recommendedAsrHighPass = AsrHighPassOption.DESK_ANTI_VIBRATION_140_HZ,
        recommendedMicDirection = MicDirectionOption.AWAY_FROM_USER
    );

    companion object {
        fun detectCurrentDevice(): DevicePreset {
            val manufacturer = runCatching { Build.MANUFACTURER }.getOrNull().orEmpty().lowercase()
            val model = runCatching { Build.MODEL }.getOrNull().orEmpty().lowercase()
            return when {
                manufacturer.contains("samsung") || model.contains("sm-x") || model.contains("tab") ->
                    SAMSUNG_TAB_S10_PLUS
                else -> SONY_XPERIA_1_IV
            }
        }

        fun currentDeviceDisplayName(): String {
            val manufacturer = runCatching { Build.MANUFACTURER }.getOrNull().orEmpty().trim()
            val model = runCatching { Build.MODEL }.getOrNull().orEmpty().trim()
            return listOf(manufacturer, model).filter { it.isNotEmpty() }.joinToString(" ")
                .ifEmpty { "Android 设备" }
        }
    }
}

/**
 * 音频源选项。
 */
enum class AudioSourceOption(
    val displayName: String,
    val description: String,
    val androidSource: Int
) {
    CAMCORDER(
        displayName = "CAMCORDER 远场定向",
        description = "远场高增益定向拾音，适合大教室中后排录讲台",
        androidSource = MediaRecorder.AudioSource.CAMCORDER
    ),
    UNPROCESSED(
        displayName = "UNPROCESSED 原始未处理",
        description = "绕过系统通话降噪，保留最原始声场",
        androidSource = MediaRecorder.AudioSource.UNPROCESSED
    ),
    VOICE_RECOGNITION(
        displayName = "VOICE_RECOGNITION 语音预设",
        description = "系统语音识别预设，适合前排或环境较吵教室",
        androidSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
    )
}

/**
 * AudioRecord 原生麦克风指向性设置（MicrophoneDirection）。
 */
enum class MicDirectionOption(
    val displayName: String,
    val androidDirection: Int
) {
    UNSPECIFIED(
        displayName = "系统默认",
        androidDirection = MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED
    ),
    AWAY_FROM_USER(
        displayName = "朝向讲台",
        androidDirection = MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER
    ),
    TOWARDS_USER(
        displayName = "朝向自己",
        androidDirection = MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER
    )
}

/**
 * 主轨高通抗震截止频率切换。
 */
enum class AsrHighPassOption(
    val cutoffHz: Double,
    val displayName: String,
    val description: String
) {
    STANDARD_100_HZ(
        cutoffHz = 100.0,
        displayName = "100 Hz 标准",
        description = "滤除空调低频嗡鸣，完整保留人声基频"
    ),
    DESK_ANTI_VIBRATION_140_HZ(
        cutoffHz = 140.0,
        displayName = "140 Hz 贴桌抗震",
        description = "强效抑制平板贴放课桌时的手写笔敲击与桌面共振，不切碎远处讲台人声"
    )
}

/**
 * 采集采样率档位（16-bit PCM 单声道）。
 */
enum class SampleRateOption(
    val hz: Int,
    val label: String,
    val hint: String
) {
    RATE_48000(
        hz = 48_000,
        label = "48 kHz 高保真",
        hint = "约 345 MB/小时（单轨）"
    ),
    RATE_16000(
        hz = 16_000,
        label = "16 kHz 轻量",
        hint = "与 Whisper 原生一致，2 小时仅约 230 MB"
    )
}

/**
 * 双轨录制模式。
 */
enum class RecordingMode(
    val displayName: String,
    val includesAsrRaw: Boolean,
    val includesCleanListen: Boolean
) {
    DUAL_TRACK(
        displayName = "双轨同步",
        includesAsrRaw = true,
        includesCleanListen = true
    ),
    ASR_ONLY(
        displayName = "仅转录干声轨",
        includesAsrRaw = true,
        includesCleanListen = false
    ),
    CLEAN_ONLY(
        displayName = "仅降噪清晰轨",
        includesAsrRaw = false,
        includesCleanListen = true
    )
}

/**
 * 辅轨维纳谱减降噪强度。
 */
enum class DenoiseStrength(
    val displayName: String,
    val overSubtractionAlpha: Float,
    val gainFloor: Float
) {
    LIGHT(
        displayName = "轻度",
        overSubtractionAlpha = 0.85f,
        gainFloor = 0.30f
    ),
    STANDARD(
        displayName = "标准",
        overSubtractionAlpha = 1.20f,
        gainFloor = 0.18f
    ),
    STRONG(
        displayName = "增强",
        overSubtractionAlpha = 1.65f,
        gainFloor = 0.10f
    )
}

/**
 * 实时电平与波形快照。
 */
data class AudioMeters(
    val asrDbfs: Float = -60f,
    val cleanDbfs: Float = -60f,
    val waveform: List<Float> = emptyList()
)

/**
 * 录音全局配置。
 */
data class RecordingConfig(
    val courseTitle: String = "未命名课程",
    val devicePreset: DevicePreset = DevicePreset.SONY_XPERIA_1_IV,
    val audioSource: AudioSourceOption = AudioSourceOption.CAMCORDER,
    val micDirection: MicDirectionOption = MicDirectionOption.AWAY_FROM_USER,
    val asrHighPass: AsrHighPassOption = AsrHighPassOption.STANDARD_100_HZ,
    val sampleRate: SampleRateOption = SampleRateOption.RATE_48000,
    val recordingMode: RecordingMode = RecordingMode.DUAL_TRACK,
    val denoiseStrength: DenoiseStrength = DenoiseStrength.STANDARD
) {
    companion object {
        fun fromDetectedDevice(): RecordingConfig {
            val preset = DevicePreset.detectCurrentDevice()
            return RecordingConfig(
                devicePreset = preset,
                audioSource = preset.recommendedSource,
                micDirection = preset.recommendedMicDirection,
                asrHighPass = preset.recommendedAsrHighPass
            )
        }
    }
}

/**
 * 实时录制运行状态。
 */
data class RecordingRuntimeState(
    val isRecording: Boolean = false,
    val elapsedMillis: Long = 0L,
    val writtenBytes: Long = 0L,
    val activeSourceLabel: String = "",
    val directionStatusNote: String? = null,
    val fallbackNotice: String? = null,
    val meters: AudioMeters = AudioMeters(),
    val errorMessage: String? = null
)

/**
 * 回放试听轨道类型。
 */
enum class TrackKind(val displayName: String) {
    ASR_RAW("干声轨"),
    CLEAN_LISTEN("降噪轨")
}

/**
 * 按场次分组的历史录音条目。
 */
data class RecordingSession(
    val sessionId: String,
    val courseName: String,
    val timestampDisplay: String,
    val createdAtMillis: Long,
    val asrFile: File?,
    val cleanFile: File?,
    val durationMillis: Long,
    val totalBytes: Long
)

/**
 * 历史录音试听播放器状态。
 */
data class PlaybackState(
    val sessionId: String? = null,
    val trackKind: TrackKind = TrackKind.CLEAN_LISTEN,
    val isPlaying: Boolean = false,
    val positionMillis: Int = 0,
    val durationMillis: Int = 0
)
