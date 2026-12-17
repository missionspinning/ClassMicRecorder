package com.sjtu.classmic.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sjtu.classmic.audio.AudioPlayerController
import com.sjtu.classmic.audio.AudioRepository
import com.sjtu.classmic.model.AsrHighPassOption
import com.sjtu.classmic.model.AudioSourceOption
import com.sjtu.classmic.model.DenoiseStrength
import com.sjtu.classmic.model.DevicePreset
import com.sjtu.classmic.model.MicDirectionOption
import com.sjtu.classmic.model.PlaybackState
import com.sjtu.classmic.model.RecordingConfig
import com.sjtu.classmic.model.RecordingMode
import com.sjtu.classmic.model.RecordingRuntimeState
import com.sjtu.classmic.model.RecordingSession
import com.sjtu.classmic.model.SampleRateOption
import com.sjtu.classmic.model.TrackKind
import com.sjtu.classmic.service.ClassMicRecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = AudioRepository(appContext)
    private val playerController = AudioPlayerController(viewModelScope)

    private val _config = MutableStateFlow(RecordingConfig.fromDetectedDevice())
    val config: StateFlow<RecordingConfig> = _config.asStateFlow()

    private val _runtimeState = MutableStateFlow(RecordingRuntimeState())
    val runtimeState: StateFlow<RecordingRuntimeState> = _runtimeState.asStateFlow()

    private val _sessions = MutableStateFlow<List<RecordingSession>>(emptyList())
    val sessions: StateFlow<List<RecordingSession>> = _sessions.asStateFlow()

    val playbackState: StateFlow<PlaybackState> = playerController.playbackState

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private var boundService: ClassMicRecordingService? = null
    private var isBound = false
    private var stateCollectJob: Job? = null
    private var savedEventJob: Job? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? ClassMicRecordingService.LocalBinder ?: return
            val recService = localBinder.getService()
            boundService = recService

            stateCollectJob?.cancel()
            stateCollectJob = viewModelScope.launch {
                recService.runtimeState.collect { state ->
                    _runtimeState.value = state
                }
            }

            savedEventJob?.cancel()
            savedEventJob = viewModelScope.launch {
                recService.sessionSavedEvents.collect {
                    refreshSessions()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            stateCollectJob?.cancel()
            savedEventJob?.cancel()
        }
    }

    init {
        bindService()
        refreshSessions()
    }

    fun bindService() {
        if (isBound) return
        val intent = Intent(appContext, ClassMicRecordingService::class.java)
        isBound = appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    fun updateCourseTitle(title: String) {
        _config.value = _config.value.copy(courseTitle = title)
    }

    fun applyDevicePreset(preset: DevicePreset) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(
            devicePreset = preset,
            audioSource = preset.recommendedSource,
            micDirection = preset.recommendedMicDirection,
            asrHighPass = preset.recommendedAsrHighPass
        )
    }

    fun updateAudioSource(source: AudioSourceOption) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(audioSource = source)
    }

    fun updateMicDirection(direction: MicDirectionOption) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(micDirection = direction)
    }

    fun updateAsrHighPass(option: AsrHighPassOption) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(asrHighPass = option)
    }

    fun updateSampleRate(rate: SampleRateOption) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(sampleRate = rate)
    }

    fun updateRecordingMode(mode: RecordingMode) {
        if (_runtimeState.value.isRecording) return
        _config.value = _config.value.copy(recordingMode = mode)
    }

    fun updateDenoiseStrength(strength: DenoiseStrength) {
        _config.value = _config.value.copy(denoiseStrength = strength)
        boundService?.updateDenoiseStrength(strength)
    }

    fun startRecording() {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _statusBanner.value = "缺少麦克风录音权限，请先授予权限"
            return
        }
        // 开始录音前停止历史试听，避免扬声器外放被回录
        playerController.stop()
        val startIntent = ClassMicRecordingService.createStartIntent(appContext, _config.value)
        ContextCompat.startForegroundService(appContext, startIntent)
        bindService()
    }

    fun stopRecording() {
        val service = boundService
        if (service != null) {
            service.stopRecording()
        } else {
            val stopIntent = Intent(appContext, ClassMicRecordingService::class.java).apply {
                action = ClassMicRecordingService.ACTION_STOP_RECORDING
            }
            appContext.startService(stopIntent)
        }
    }

    fun refreshSessions() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                repository.loadSessions()
            }
            _sessions.value = loaded
        }
    }

    fun togglePlaySession(session: RecordingSession, trackKind: TrackKind? = null) {
        playerController.playOrToggle(session, trackKind)
    }

    fun switchPlayTrack(session: RecordingSession, trackKind: TrackKind) {
        playerController.switchTrack(session, trackKind)
    }

    fun seekPlayback(positionMillis: Int) {
        playerController.seekTo(positionMillis)
    }

    fun stopPlayback() {
        playerController.stop()
    }

    fun createShareIntent(file: File): Intent {
        return repository.createShareIntent(file, "分享 ${file.name}")
    }

    fun exportToPublicMusic(file: File) {
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) {
                repository.exportToPublicMusic(file)
            }
            _statusBanner.value = if (uri != null) {
                "已导出至系统目录 Music/ClassMic/${file.name}"
            } else {
                "导出失败，请检查存储空间"
            }
        }
    }

    fun deleteSession(session: RecordingSession) {
        if (playbackState.value.sessionId == session.sessionId) {
            playerController.stop()
        }
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                repository.deleteSession(session)
            }
            _statusBanner.value = if (deleted) "已删除该场次录音" else "部分文件未能删除"
            refreshSessions()
        }
    }

    fun dismissBanner() {
        _statusBanner.value = null
    }

    override fun onCleared() {
        playerController.stop()
        if (isBound) {
            runCatching { appContext.unbindService(serviceConnection) }
            isBound = false
        }
        super.onCleared()
    }
}
