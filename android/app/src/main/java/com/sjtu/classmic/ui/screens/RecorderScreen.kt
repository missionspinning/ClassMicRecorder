package com.sjtu.classmic.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sjtu.classmic.model.AsrHighPassOption
import com.sjtu.classmic.model.AudioSourceOption
import com.sjtu.classmic.model.DenoiseStrength
import com.sjtu.classmic.model.DevicePreset
import com.sjtu.classmic.model.MicDirectionOption
import com.sjtu.classmic.model.RecordingConfig
import com.sjtu.classmic.model.RecordingMode
import com.sjtu.classmic.model.RecordingRuntimeState
import com.sjtu.classmic.model.SampleRateOption
import com.sjtu.classmic.service.ClassMicRecordingService
import com.sjtu.classmic.ui.components.LiveAudioMonitorCard
import java.util.Locale

@Composable
fun RecorderScreen(
    config: RecordingConfig,
    runtimeState: RecordingRuntimeState,
    hasMicPermission: Boolean,
    onCourseTitleChange: (String) -> Unit,
    onDevicePresetSelect: (DevicePreset) -> Unit,
    onAudioSourceSelect: (AudioSourceOption) -> Unit,
    onMicDirectionSelect: (MicDirectionOption) -> Unit,
    onAsrHighPassSelect: (AsrHighPassOption) -> Unit,
    onSampleRateSelect: (SampleRateOption) -> Unit,
    onRecordingModeSelect: (RecordingMode) -> Unit,
    onDenoiseStrengthSelect: (DenoiseStrength) -> Unit,
    onToggleRecording: () -> Unit,
    onRequestMicPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isRecording = runtimeState.isRecording
    val scrollState = rememberScrollState()
    val detectedDeviceName = remember { DevicePreset.currentDeviceDisplayName() }

    val trackCount = (if (config.recordingMode.includesAsrRaw) 1 else 0) +
        (if (config.recordingMode.includesCleanListen) 1 else 0)
    val estimatedMbPerHour =
        (config.sampleRate.hz.toDouble() * 2.0 * trackCount * 3600.0) / (1024.0 * 1024.0)
    val writtenMb = runtimeState.writtenBytes / (1024.0 * 1024.0)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 课程标签输入
        OutlinedTextField(
            value = config.courseTitle,
            onValueChange = onCourseTitleChange,
            enabled = !isRecording,
            singleLine = true,
            label = { Text("课程名称 / 场次标签") },
            placeholder = { Text("例如：最优化方法 第13周") },
            leadingIcon = {
                Icon(imageVector = Icons.Rounded.GraphicEq, contentDescription = null)
            },
            modifier = Modifier.fillMaxWidth()
        )

        // 计时与体积状态卡片
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = ClassMicRecordingService.formatDuration(runtimeState.elapsedMillis),
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = if (isRecording) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                Text(
                    text = if (isRecording) {
                        String.format(
                            Locale.US,
                            "已写入 %.2f MB · 预计 %.0f MB/小时",
                            writtenMb,
                            estimatedMbPerHour
                        )
                    } else {
                        String.format(
                            Locale.US,
                            "预计双轨/单轨体积：%.0f MB/小时（%d Hz 16-bit PCM）",
                            estimatedMbPerHour,
                            config.sampleRate.hz
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (runtimeState.activeSourceLabel.isNotBlank()) {
                    Text(
                        text = "当前输入：${runtimeState.activeSourceLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }

                runtimeState.directionStatusNote?.let { dirNote ->
                    Text(
                        text = dirNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                runtimeState.fallbackNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                runtimeState.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // 实时波形与双轨 dBFS 电平表
        LiveAudioMonitorCard(
            meters = runtimeState.meters,
            isRecording = isRecording,
            recordingMode = config.recordingMode
        )

        // 参数设置区块
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SectionTitle(
                    title = "设备硬件优化预设（已识别：$detectedDeviceName）",
                    subtitle = config.devicePreset.subtitle
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DevicePreset.entries.forEach { preset ->
                        FilterChip(
                            selected = config.devicePreset == preset,
                            onClick = { onDevicePresetSelect(preset) },
                            enabled = !isRecording,
                            label = { Text(preset.displayName) }
                        )
                    }
                }

                SectionTitle("音频源模式", subtitle = config.audioSource.description)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AudioSourceOption.entries.forEach { source ->
                        FilterChip(
                            selected = config.audioSource == source,
                            onClick = { onAudioSourceSelect(source) },
                            enabled = !isRecording,
                            label = { Text(source.displayName) }
                        )
                    }
                }

                SectionTitle(
                    title = "麦克风指向性（MicrophoneDirection）",
                    subtitle = "优先设定阵元拾音朝向，部分系统 ROM 若不支持将安全回退"
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MicDirectionOption.entries.forEach { direction ->
                        FilterChip(
                            selected = config.micDirection == direction,
                            onClick = { onMicDirectionSelect(direction) },
                            enabled = !isRecording,
                            label = { Text(direction.displayName) }
                        )
                    }
                }

                SectionTitle("主轨抗震高通截止频率", subtitle = config.asrHighPass.description)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AsrHighPassOption.entries.forEach { highPass ->
                        FilterChip(
                            selected = config.asrHighPass == highPass,
                            onClick = { onAsrHighPassSelect(highPass) },
                            enabled = !isRecording,
                            label = { Text(highPass.displayName) }
                        )
                    }
                }

                SectionTitle("采样率档位", subtitle = config.sampleRate.hint)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SampleRateOption.entries.forEach { rate ->
                        FilterChip(
                            selected = config.sampleRate == rate,
                            onClick = { onSampleRateSelect(rate) },
                            enabled = !isRecording,
                            label = { Text(rate.label) }
                        )
                    }
                }

                SectionTitle("录制轨道模式")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RecordingMode.entries.forEach { mode ->
                        FilterChip(
                            selected = config.recordingMode == mode,
                            onClick = { onRecordingModeSelect(mode) },
                            enabled = !isRecording,
                            label = { Text(mode.displayName) }
                        )
                    }
                }

                if (config.recordingMode.includesCleanListen) {
                    SectionTitle(
                        "辅轨维纳谱减降噪强度",
                        subtitle = if (isRecording) "录制过程中可实时切换降噪强度" else "标准档采用过减系数 1.2 与增益地板 0.18，保护远处人声"
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DenoiseStrength.entries.forEach { strength ->
                            FilterChip(
                                selected = config.denoiseStrength == strength,
                                onClick = { onDenoiseStrengthSelect(strength) },
                                label = { Text(strength.displayName) }
                            )
                        }
                    }
                }
            }
        }

        // 录音主按钮
        if (!hasMicPermission && !isRecording) {
            Button(
                onClick = onRequestMicPermission,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(imageVector = Icons.Rounded.Mic, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("授予麦克风权限以开始录音")
            }
        } else {
            Button(
                onClick = onToggleRecording,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRecording) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(
                    imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isRecording) "停止录制并保存 WAV" else "开始双轨拾音",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun SectionTitle(title: String, subtitle: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
