package com.sjtu.classmic.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import com.sjtu.classmic.model.PlaybackState
import com.sjtu.classmic.model.RecordingSession
import com.sjtu.classmic.model.TrackKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 历史录音双轨对比播放器：支持在干声轨与降噪轨之间保持播放位置无缝切换试听。
 */
class AudioPlayerController(
    private val scope: CoroutineScope
) {
    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null

    fun playOrToggle(session: RecordingSession, preferredTrack: TrackKind? = null) {
        val current = _playbackState.value
        val targetTrack = preferredTrack ?: resolveDefaultTrack(session)

        if (current.sessionId == session.sessionId && current.trackKind == targetTrack && mediaPlayer != null) {
            togglePauseResume()
            return
        }

        // 若同一场次切换轨道，保留当前进度实现 A/B 实时对比试听
        val resumePositionMs = if (current.sessionId == session.sessionId && mediaPlayer != null) {
            runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)
        } else {
            0
        }

        val targetFile = resolveFileForTrack(session, targetTrack) ?: return
        startPlayback(session.sessionId, targetTrack, targetFile, resumePositionMs)
    }

    fun switchTrack(session: RecordingSession, trackKind: TrackKind) {
        val targetFile = resolveFileForTrack(session, trackKind) ?: return
        val current = _playbackState.value
        if (current.sessionId == session.sessionId && current.trackKind == trackKind) return

        val resumePos = if (current.sessionId == session.sessionId && mediaPlayer != null) {
            runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        startPlayback(session.sessionId, trackKind, targetFile, resumePos)
    }

    fun seekTo(positionMillis: Int) {
        val player = mediaPlayer ?: return
        val clamped = positionMillis.coerceIn(0, _playbackState.value.durationMillis.coerceAtLeast(0))
        runCatching {
            player.seekTo(clamped)
            _playbackState.value = _playbackState.value.copy(positionMillis = clamped)
        }
    }

    fun stop() {
        progressJob?.cancel()
        progressJob = null
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.release()
        }
        mediaPlayer = null
        _playbackState.value = PlaybackState()
    }

    private fun togglePauseResume() {
        val player = mediaPlayer ?: return
        if (player.isPlaying) {
            player.pause()
            _playbackState.value = _playbackState.value.copy(isPlaying = false)
        } else {
            player.start()
            _playbackState.value = _playbackState.value.copy(isPlaying = true)
            startProgressTicker()
        }
    }

    private fun startPlayback(
        sessionId: String,
        trackKind: TrackKind,
        file: File,
        startPositionMs: Int
    ) {
        stopInternalKeepState()
        val player = MediaPlayer()
        mediaPlayer = player
        runCatching {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            player.setDataSource(file.absolutePath)
            player.prepare()
            val duration = player.duration.coerceAtLeast(0)
            val safeSeek = startPositionMs.coerceIn(0, duration)
            if (safeSeek > 0) {
                player.seekTo(safeSeek)
            }
            player.setOnCompletionListener {
                progressJob?.cancel()
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = false,
                    positionMillis = 0
                )
            }
            player.start()
            _playbackState.value = PlaybackState(
                sessionId = sessionId,
                trackKind = trackKind,
                isPlaying = true,
                positionMillis = safeSeek,
                durationMillis = duration
            )
            startProgressTicker()
        }.onFailure {
            stop()
        }
    }

    private fun stopInternalKeepState() {
        progressJob?.cancel()
        progressJob = null
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val player = mediaPlayer ?: break
                if (player.isPlaying) {
                    val pos = runCatching { player.currentPosition }.getOrDefault(0)
                    _playbackState.value = _playbackState.value.copy(positionMillis = pos)
                }
                delay(150L)
            }
        }
    }

    private fun resolveDefaultTrack(session: RecordingSession): TrackKind {
        return if (session.cleanFile != null) TrackKind.CLEAN_LISTEN else TrackKind.ASR_RAW
    }

    private fun resolveFileForTrack(session: RecordingSession, track: TrackKind): File? {
        return when (track) {
            TrackKind.ASR_RAW -> session.asrFile
            TrackKind.CLEAN_LISTEN -> session.cleanFile
        }
    }
}
