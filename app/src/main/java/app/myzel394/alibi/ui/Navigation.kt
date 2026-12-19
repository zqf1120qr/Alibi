package app.myzel394.alibi.ui

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.myzel394.alibi.MainActivity
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.ui.enums.Screen
import app.myzel394.alibi.ui.models.AudioRecorderModel
import app.myzel394.alibi.ui.models.VideoRecorderModel
import app.myzel394.alibi.ui.screens.AboutScreen
import app.myzel394.alibi.ui.screens.CustomRecordingNotificationsScreen
import app.myzel394.alibi.ui.screens.HistoryScreen
import app.myzel394.alibi.ui.screens.RecorderScreen
import app.myzel394.alibi.ui.screens.SettingsScreen
import app.myzel394.alibi.ui.screens.WelcomeScreen
import app.myzel394.alibi.ui.utils.PermissionHelper
import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import kotlinx.coroutines.delay

const val SCALE_IN = 1.25f
const val DEBUG_SKIP_WELCOME = false;

@Composable
fun Navigation(
    audioRecorder: AudioRecorderModel = viewModel(),
    videoRecorder: VideoRecorderModel = viewModel(),
    pendingShortcutAction: String? = null,
    onShortcutActionConsumed: () -> Unit = {},
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val settings = context
        .dataStore
        .data
        .collectAsState(initial = null)
        .value ?: return

    DisposableEffect(Unit) {
        audioRecorder.bindToService(context)
        videoRecorder.bindToService(context)

        onDispose {
            audioRecorder.unbindFromService(context)
            videoRecorder.unbindFromService(context)
        }
    }

    LaunchedEffect(pendingShortcutAction, settings.hasSeenOnboarding) {
        val action = pendingShortcutAction ?: return@LaunchedEffect
        if (!settings.hasSeenOnboarding && !DEBUG_SKIP_WELCOME) {
            return@LaunchedEffect
        }
        onShortcutActionConsumed()
        when (action) {
            MainActivity.ACTION_OPEN_HISTORY -> {
                navController.navigate(Screen.History.route) {
                    launchSingleTop = true
                }
            }

            MainActivity.ACTION_QUICK_AUDIO -> {
                navController.navigate(Screen.AudioRecorder.route) {
                    launchSingleTop = true
                }
                if (!audioRecorder.isInRecording &&
                    !videoRecorder.isInRecording &&
                    PermissionHelper.hasGranted(context, Manifest.permission.RECORD_AUDIO)
                ) {
                    delay(120L)
                    audioRecorder.startRecording(context, settings)
                }
            }

            MainActivity.ACTION_QUICK_VIDEO -> {
                navController.navigate(Screen.AudioRecorder.route) {
                    launchSingleTop = true
                }
                if (!audioRecorder.isInRecording &&
                    !videoRecorder.isInRecording &&
                    PermissionHelper.hasGranted(context, Manifest.permission.CAMERA)
                ) {
                    delay(120L)
                    videoRecorder.cameraID = CameraCharacteristics.LENS_FACING_BACK
                    videoRecorder.enableAudio = PermissionHelper.hasGranted(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    )
                    videoRecorder.startRecording(context, settings)
                }
            }

            MainActivity.ACTION_QUICK_SAVE -> {
                navController.navigate(Screen.AudioRecorder.route) {
                    launchSingleTop = true
                }
                delay(200L)
                when {
                    audioRecorder.isInRecording -> {
                        audioRecorder.recorderService?.startNewCycleAndAwait()
                        runCatching { audioRecorder.onRecordingSave(false).join() }
                    }
                    videoRecorder.isInRecording -> {
                        videoRecorder.recorderService?.startNewCycleAndAwait()
                        runCatching { videoRecorder.onRecordingSave(false).join() }
                    }
                    settings.lastRecording != null -> {
                        when (settings.lastRecording.type) {
                            app.myzel394.alibi.db.RecordingInformation.Type.AUDIO ->
                                runCatching { audioRecorder.onRecordingSave(false).join() }
                            app.myzel394.alibi.db.RecordingInformation.Type.VIDEO ->
                                runCatching { videoRecorder.onRecordingSave(false).join() }
                        }
                    }
                }
            }
        }
    }

    NavHost(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.background),
        navController = navController,
        startDestination = if (settings.hasSeenOnboarding || DEBUG_SKIP_WELCOME) Screen.AudioRecorder.route else Screen.Welcome.route,
    ) {
        composable(Screen.Welcome.route) {
            WelcomeScreen(
                onNavigateToAudioRecorderScreen = {
                    val mainHandler = ContextCompat.getMainExecutor(context)

                    mainHandler.execute {
                        navController.navigate(Screen.AudioRecorder.route)
                    }
                },
            )
        }
        composable(
            Screen.AudioRecorder.route,
            enterTransition = {
                when (initialState.destination.route) {
                    Screen.Welcome.route -> null
                    else -> scaleIn(initialScale = SCALE_IN) + fadeIn()
                }
            },
            exitTransition = {
                scaleOut(targetScale = SCALE_IN) + fadeOut(tween(durationMillis = 150))
            }
        ) {
            RecorderScreen(
                onNavigateToSettingsScreen = {
                    navController.navigate(Screen.Settings.route)
                },
                onNavigateToHistoryScreen = {
                    navController.navigate(Screen.History.route)
                },
                audioRecorder = audioRecorder,
                videoRecorder = videoRecorder,
                settings = settings,
            )
        }
        composable(
            Screen.Settings.route,
            enterTransition = {
                scaleIn(initialScale = 1 / SCALE_IN) + fadeIn()
            },
            exitTransition = {
                scaleOut(targetScale = 1 / SCALE_IN) + fadeOut(tween(durationMillis = 150))
            }
        ) {
            SettingsScreen(
                onBackNavigate = navController::popBackStack,
                onNavigateToCustomRecordingNotifications = {
                    navController.navigate(Screen.CustomRecordingNotifications.route)
                },
                onNavigateToAboutScreen = { navController.navigate(Screen.About.route) },
                audioRecorder = audioRecorder,
                videoRecorder = videoRecorder,
            )
        }
        composable(
            Screen.CustomRecordingNotifications.route,
            enterTransition = {
                slideInHorizontally(
                    initialOffsetX = { it -> it / 2 }
                ) + fadeIn()
            },
            exitTransition = {
                slideOutHorizontally(
                    targetOffsetX = { it -> it / 2 }
                ) + fadeOut(tween(150))
            }
        ) {
            CustomRecordingNotificationsScreen(
                onBackNavigate = navController::popBackStack
            )
        }
        composable(
            Screen.About.route,
            enterTransition = {
                scaleIn()
            },
            exitTransition = {
                scaleOut() + fadeOut(tween(150))
            }
        ) {
            AboutScreen(
                onBackNavigate = navController::popBackStack,
            )
        }
        composable(
            Screen.History.route,
            enterTransition = {
                slideInHorizontally(initialOffsetX = { it / 2 }) + fadeIn()
            },
            exitTransition = {
                slideOutHorizontally(targetOffsetX = { it / 2 }) + fadeOut(tween(150))
            }
        ) {
            HistoryScreen(
                onBackNavigate = navController::popBackStack,
            )
        }
    }
}
