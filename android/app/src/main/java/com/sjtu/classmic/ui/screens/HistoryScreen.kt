package com.sjtu.classmic.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sjtu.classmic.model.PlaybackState
import com.sjtu.classmic.model.RecordingSession
import com.sjtu.classmic.model.TrackKind
import com.sjtu.classmic.service.ClassMicRecordingService
import java.io.File
import java.util.Locale

@Composable
fun HistoryScreen(
    sessions: List<RecordingSession>,
    playbackState: PlaybackState,
    onPlayOrToggle: (RecordingSession, TrackKind?) -> Unit,
    onSwitchTrack: (RecordingSession, TrackKind) -> Unit,
    onSeek: (Int) -> Unit,
    onStopPlayback: () -> Unit,
    onShareFile: (File) -> Unit,
    onExportFile: (File) -> Unit,
    onDeleteSession: (RecordingSession) -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingDeleteSession by remember { mutableStateOf<RecordingSession?>(null) }
    var pendingShareSession by remember { mutableStateOf<RecordingSession?>(null) }

    if (sessions.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "暂无历史录音",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "录制完成的双轨 WAV 将按课程场次自动归档在此",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(sessions, key = { it.sessionId }) { session ->
                val isCurrentSession = playbackState.sessionId == session.sessionId
                SessionCard(
                    session = session,
                    isCurrentSession = isCurrentSession,
                    playbackState = playbackState,
                    onPlayOrToggle = { track -> onPlayOrToggle(session, track) },
                    onSwitchTrack = { track -> onSwitchTrack(session, track) },
                    onSeek = onSeek,
                    onStopPlayback = onStopPlayback,
                    onShareClick = {
                        if (session.asrFile != null && session.cleanFile != null) {
                            pendingShareSession = session
                        } else {
                            val single = session.cleanFile ?: session.asrFile
                            if (single != null) onShareFile(single)
                        }
                    },
                    onExportClick = {
                        val preferred = session.cleanFile ?: session.asrFile
                        if (preferred != null) onExportFile(preferred)
                    },
                    onDeleteClick = { pendingDeleteSession = session }
                )
            }
        }
    }

    pendingDeleteSession?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSession = null },
            title = { Text("删除录音场次") },
            text = { Text("确定删除「${target.courseName}」（${target.timestampDisplay}）的全部轨道文件吗？此操作不可撤销。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteSession(target)
                        pendingDeleteSession = null
                    }
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSession = null }) {
                    Text("取消")
                }
            }
        )
    }

    pendingShareSession?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingShareSession = null },
            title = { Text("选择要分享或导出的轨道") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    target.asrFile?.let { file ->
                        FilledTonalButton(
                            onClick = {
                                onShareFile(file)
                                pendingShareSession = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("分享干声轨（_asr_raw.wav）")
                        }
                    }
                    target.cleanFile?.let { file ->
                        FilledTonalButton(
                            onClick = {
                                onShareFile(file)
                                pendingShareSession = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("分享降噪轨（_clean_listen.wav）")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingShareSession = null }) {
                    Text("关闭")
                }
            }
        )
    }
}

@Composable
private fun SessionCard(
    session: RecordingSession,
    isCurrentSession: Boolean,
    playbackState: PlaybackState,
    onPlayOrToggle: (TrackKind?) -> Unit,
    onSwitchTrack: (TrackKind) -> Unit,
    onSeek: (Int) -> Unit,
    onStopPlayback: () -> Unit,
    onShareClick: () -> Unit,
    onExportClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val sizeMb = session.totalBytes / (1024.0 * 1024.0)
    val selectedTrack = if (isCurrentSession) {
        playbackState.trackKind
    } else {
        if (session.cleanFile != null) TrackKind.CLEAN_LISTEN else TrackKind.ASR_RAW
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = if (isCurrentSession) 3.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = session.courseName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "%s · 时长 %s · %.1f MB",
                            session.timestampDisplay,
                            ClassMicRecordingService.formatDuration(session.durationMillis),
                            sizeMb
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row {
                    IconButton(onClick = onExportClick) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = "导出至系统音乐目录"
                        )
                    }
                    IconButton(onClick = onShareClick) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = "分享"
                        )
                    }
                    IconButton(onClick = onDeleteClick) {
                        Icon(
                            imageVector = Icons.Rounded.Delete,
                            contentDescription = "删除",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // 双轨一键切换对比试听按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (session.cleanFile != null) {
                    FilterChip(
                        selected = selectedTrack == TrackKind.CLEAN_LISTEN,
                        onClick = {
                            if (isCurrentSession) {
                                onSwitchTrack(TrackKind.CLEAN_LISTEN)
                            } else {
                                onPlayOrToggle(TrackKind.CLEAN_LISTEN)
                            }
                        },
                        label = { Text("降噪清晰轨") }
                    )
                }
                if (session.asrFile != null) {
                    FilterChip(
                        selected = selectedTrack == TrackKind.ASR_RAW,
                        onClick = {
                            if (isCurrentSession) {
                                onSwitchTrack(TrackKind.ASR_RAW)
                            } else {
                                onPlayOrToggle(TrackKind.ASR_RAW)
                            }
                        },
                        label = { Text("转录干声轨") }
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                FilledTonalButton(
                    onClick = { onPlayOrToggle(selectedTrack) }
                ) {
                    Icon(
                        imageVector = if (isCurrentSession && playbackState.isPlaying) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isCurrentSession && playbackState.isPlaying) "暂停" else "试听")
                }
            }

            // 当前正在播放该场次时展示进度条与停止键
            if (isCurrentSession && playbackState.durationMillis > 0) {
                Column {
                    Slider(
                        value = playbackState.positionMillis.toFloat(),
                        onValueChange = { onSeek(it.toInt()) },
                        valueRange = 0f..playbackState.durationMillis.toFloat().coerceAtLeast(1f)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${ClassMicRecordingService.formatDuration(playbackState.positionMillis.toLong())} / ${
                                ClassMicRecordingService.formatDuration(playbackState.durationMillis.toLong())
                            }（${playbackState.trackKind.displayName}）",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onStopPlayback) {
                            Icon(imageVector = Icons.Rounded.Stop, contentDescription = null)
                            Spacer(modifier = Modifier.width(2.dp))
                            Text("停止")
                        }
                    }
                }
            }
        }
    }
}
