package com.sjtu.classmic.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sjtu.classmic.model.AudioMeters
import com.sjtu.classmic.model.RecordingMode
import java.util.Locale

@Composable
fun LiveAudioMonitorCard(
    meters: AudioMeters,
    isRecording: Boolean,
    recordingMode: RecordingMode,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    val bars = if (meters.waveform.isEmpty()) List(32) { 0.04f } else meters.waveform

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = if (isRecording) "实时音频波形与双轨电平" else "等待开始拾音",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(76.dp)
        ) {
            val count = bars.size.coerceAtLeast(1)
            val gap = 4.dp.toPx()
            val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
            val centerY = size.height / 2f

            for (i in 0 until count) {
                val amp = if (isRecording) bars[i].coerceIn(0.04f, 1f) else 0.05f
                val barHeight = (amp * size.height * 0.92f).coerceAtLeast(4f)
                val left = i * (barWidth + gap)
                val top = centerY - barHeight / 2f
                val color = if (isRecording) {
                    if (amp > 0.85f) Color(0xFFEF4444) else primaryColor
                } else {
                    inactiveColor
                }
                drawRoundRect(
                    color = color,
                    topLeft = Offset(left, top),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                )
            }
        }

        if (recordingMode.includesAsrRaw) {
            DbfsMeterBar(
                label = "主轨（转录高保真干声）",
                dbfs = if (isRecording) meters.asrDbfs else -60f,
                barColor = MaterialTheme.colorScheme.secondary
            )
        }

        if (recordingMode.includesCleanListen) {
            DbfsMeterBar(
                label = "辅轨（人声增强降噪）",
                dbfs = if (isRecording) meters.cleanDbfs else -60f,
                barColor = MaterialTheme.colorScheme.tertiary
            )
        }
    }
}

@Composable
private fun DbfsMeterBar(
    label: String,
    dbfs: Float,
    barColor: Color
) {
    val clampedDb = dbfs.coerceIn(-60f, 0f)
    val fractionTarget = ((clampedDb + 60f) / 60f).coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = fractionTarget,
        animationSpec = tween(durationMillis = 90),
        label = "dbfsFraction"
    )

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = String.format(Locale.US, "%.1f dBFS", clampedDb),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Spacer(
                modifier = Modifier
                    .fillMaxWidth(animatedFraction)
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (clampedDb > -3f) Color(0xFFEF4444) else barColor)
            )
        }
    }
}
