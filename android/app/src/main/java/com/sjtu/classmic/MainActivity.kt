package com.sjtu.classmic

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sjtu.classmic.ui.MainViewModel
import com.sjtu.classmic.ui.screens.HistoryScreen
import com.sjtu.classmic.ui.screens.RecorderScreen
import com.sjtu.classmic.ui.theme.ClassMicTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ClassMicTheme {
                ClassMicApp()
            }
        }
    }
}

@Composable
private fun ClassMicApp(viewModel: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val config by viewModel.config.collectAsState()
    val runtimeState by viewModel.runtimeState.collectAsState()
    val sessions by viewModel.sessions.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val statusBanner by viewModel.statusBanner.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasMicPermission = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    // minSdk = 34 (Android 14+)，统一申请麦克风与通知栏权限
    val requestPermissionsAction = {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS
            )
        )
    }

    LaunchedEffect(Unit) {
        if (!hasMicPermission) {
            requestPermissionsAction()
        }
    }

    LaunchedEffect(statusBanner) {
        val msg = statusBanner ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.dismissBanner()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpandedLayout = maxWidth >= 720.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "课堂拾音 ClassMic",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isExpandedLayout) {
                                    "平板双栏工作台 · Xperia 1 IV / Tab S10+ 双轨实时降噪"
                                } else {
                                    "Xperia 1 IV / Tab S10+ 双轨实时降噪引擎"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isExpandedLayout) {
                            Text(
                                text = "历史场次 ${sessions.size}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            },
            bottomBar = {
                if (!isExpandedLayout) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = { Icon(imageVector = Icons.Rounded.Mic, contentDescription = null) },
                            label = { Text("实时拾音") }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = {
                                selectedTab = 1
                                viewModel.refreshSessions()
                            },
                            icon = { Icon(imageVector = Icons.Rounded.Folder, contentDescription = null) },
                            label = { Text("历史录音 (${sessions.size})") }
                        )
                    }
                }
            }
        ) { innerPadding ->
            val recorderContent: @Composable (Modifier) -> Unit = { mod ->
                RecorderScreen(
                    config = config,
                    runtimeState = runtimeState,
                    hasMicPermission = hasMicPermission,
                    onCourseTitleChange = viewModel::updateCourseTitle,
                    onDevicePresetSelect = viewModel::applyDevicePreset,
                    onAudioSourceSelect = viewModel::updateAudioSource,
                    onMicDirectionSelect = viewModel::updateMicDirection,
                    onAsrHighPassSelect = viewModel::updateAsrHighPass,
                    onSampleRateSelect = viewModel::updateSampleRate,
                    onRecordingModeSelect = viewModel::updateRecordingMode,
                    onDenoiseStrengthSelect = viewModel::updateDenoiseStrength,
                    onToggleRecording = {
                        if (runtimeState.isRecording) {
                            viewModel.stopRecording()
                        } else if (hasMicPermission) {
                            viewModel.startRecording()
                        } else {
                            requestPermissionsAction()
                        }
                    },
                    onRequestMicPermission = requestPermissionsAction,
                    modifier = mod
                )
            }

            val historyContent: @Composable (Modifier) -> Unit = { mod ->
                HistoryScreen(
                    sessions = sessions,
                    playbackState = playbackState,
                    onPlayOrToggle = viewModel::togglePlaySession,
                    onSwitchTrack = viewModel::switchPlayTrack,
                    onSeek = viewModel::seekPlayback,
                    onStopPlayback = viewModel::stopPlayback,
                    onShareFile = { file ->
                        context.startActivity(viewModel.createShareIntent(file))
                    },
                    onExportFile = viewModel::exportToPublicMusic,
                    onDeleteSession = viewModel::deleteSession,
                    modifier = mod
                )
            }

            if (isExpandedLayout) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    recorderContent(
                        Modifier
                            .weight(0.48f)
                            .fillMaxHeight()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(1.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    )
                    historyContent(
                        Modifier
                            .weight(0.52f)
                            .fillMaxHeight()
                    )
                }
            } else if (selectedTab == 0) {
                recorderContent(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            } else {
                historyContent(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
        }
    }
}
