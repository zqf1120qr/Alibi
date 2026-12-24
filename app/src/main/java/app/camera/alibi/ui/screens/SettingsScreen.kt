package app.camera.alibi.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.dataStore
import app.camera.alibi.helpers.CameraCapabilitiesProbe
import app.camera.alibi.ui.SUPPORTS_DARK_MODE_NATIVELY
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AboutTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AudioRecorderEncoderTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AudioRecorderOutputFormatTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AudioRecorderSamplingRateTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AudioRecorderShowAllMicrophonesTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.AutomationAndQuickTriggerTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.BackgroundKeepAliveTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.CrashSafeFmp4Tile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.CustomNotificationTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.ZeroGapAudioAndVadTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.DeleteRecordingsImmediatelyTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.DividerTitle
import app.camera.alibi.ui.components.SettingsScreen.Tiles.EnableAppLockTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.FilenameFormatTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.ImportExport
import app.camera.alibi.ui.components.SettingsScreen.Tiles.IntervalDurationTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.MaxDurationTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.SaveFolderTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.VideoCameraCapabilitiesTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.VideoRecorderBitrateTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.VideoRecorderFrameRateTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.VideoRecorderQualityTile
import app.camera.alibi.ui.components.SettingsScreen.Tiles.VideoRecorderStabilizationTile
import app.camera.alibi.ui.components.SettingsScreen.atoms.InAppLanguagePicker
import app.camera.alibi.ui.components.SettingsScreen.atoms.ThemeSelector
import app.camera.alibi.ui.components.atoms.GlobalSwitch
import app.camera.alibi.ui.components.atoms.MessageBox
import app.camera.alibi.ui.components.atoms.MessageType
import app.camera.alibi.ui.effects.rememberSettings
import app.camera.alibi.ui.models.AudioRecorderModel
import app.camera.alibi.ui.models.VideoRecorderModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBackNavigate: () -> Unit,
    onNavigateToCustomRecordingNotifications: () -> Unit,
    onNavigateToAboutScreen: () -> Unit,
    audioRecorder: AudioRecorderModel,
    videoRecorder: VideoRecorderModel,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState()
    )

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                snackbar = {
                    Snackbar(
                        snackbarData = it,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        actionColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        actionContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        dismissActionContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            )
        },
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(stringResource(R.string.ui_settings_title))
                },
                navigationIcon = {
                    IconButton(onClick = onBackNavigate) {
                        val label = stringResource(R.string.goBack)
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = label,
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val scope = rememberCoroutineScope()
            val context = LocalContext.current
            val dataStore = context.dataStore
            val settings = rememberSettings()
            var cameraCapabilities by remember {
                mutableStateOf(CameraCapabilitiesProbe.probeCamera2Only(context))
            }
            var isProbingCapabilities by remember { mutableStateOf(true) }

            LaunchedEffect(Unit) {
                cameraCapabilities = CameraCapabilitiesProbe.probeAll(context)
                isProbingCapabilities = false
            }

            // Show alert
            if (audioRecorder.isInRecording || videoRecorder.isInRecording) {
                Box(
                    modifier = Modifier
                        .padding(16.dp)
                ) {
                    MessageBox(
                        type = MessageType.WARNING,
                        title = stringResource(R.string.ui_settings_hint_recordingActive_title),
                        message = stringResource(R.string.ui_settings_hint_recordingActive_message),
                    )
                }
            }
            if (!SUPPORTS_DARK_MODE_NATIVELY) {
                ThemeSelector()
            }
            MaxDurationTile(settings = settings)
            IntervalDurationTile(settings = settings)
            InAppLanguagePicker()
            DeleteRecordingsImmediatelyTile(settings = settings)
            CustomNotificationTile(onNavigateToCustomRecordingNotifications, settings = settings)
            EnableAppLockTile(settings = settings)
            FilenameFormatTile(settings = settings, snackbarHostState = snackbarHostState)
            SaveFolderTile(
                settings = settings,
                snackbarHostState = snackbarHostState,
            )
            BackgroundKeepAliveTile()
            DividerTitle(
                title = stringResource(R.string.ui_settings_sections_quickAndAutomation_title),
                description = stringResource(R.string.ui_settings_sections_quickAndAutomation_description),
            )
            AutomationAndQuickTriggerTile(settings = settings)
            DividerTitle(
                title = stringResource(R.string.ui_settings_sections_video_title),
                description = stringResource(R.string.ui_settings_sections_video_description),
            )
            VideoRecorderQualityTile(
                settings = settings,
                capabilities = cameraCapabilities,
            )
            VideoRecorderFrameRateTile(
                settings = settings,
                capabilities = cameraCapabilities,
            )
            VideoRecorderStabilizationTile(
                settings = settings,
                capabilities = cameraCapabilities,
            )
            VideoCameraCapabilitiesTile(
                capabilities = cameraCapabilities,
                isProbing = isProbingCapabilities,
            )
            CrashSafeFmp4Tile(settings = settings)
            GlobalSwitch(
                label = stringResource(R.string.ui_settings_advancedSettings_label),
                checked = settings.showAdvancedSettings,
                onCheckedChange = {
                    scope.launch {
                        dataStore.updateData {
                            it.setShowAdvancedSettings(it.showAdvancedSettings.not())
                        }
                    }
                }
            )
            AnimatedVisibility(visible = settings.showAdvancedSettings) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(32.dp),
                ) {
                    Column {
                        DividerTitle(
                            title = stringResource(R.string.ui_settings_sections_audio_title),
                            description = stringResource(R.string.ui_settings_sections_audio_description),
                        )
                        AudioRecorderShowAllMicrophonesTile(settings = settings)
                        ZeroGapAudioAndVadTile(settings = settings)
                        AudioRecorderSamplingRateTile(settings = settings)
                        AudioRecorderEncoderTile(
                            snackbarHostState = snackbarHostState,
                            settings = settings
                        )
                        AudioRecorderOutputFormatTile(settings = settings)

                        DividerTitle(
                            title = stringResource(R.string.ui_settings_sections_video_advanced_title),
                            description = stringResource(R.string.ui_settings_sections_video_advanced_description),
                        )
                        VideoRecorderBitrateTile(settings = settings)
                    }
                    HorizontalDivider(
                        modifier = Modifier
                            .fillMaxWidth(0.5f)
                    )
                    ImportExport(snackbarHostState = snackbarHostState)
                }
            }
            AboutTile(onNavigateToAboutScreen)
        }
    }
}
