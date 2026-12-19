package app.myzel394.alibi.ui.components.RecorderScreen.atoms

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.myzel394.alibi.R
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect

/**
 * 纯黑低亮度防窥录像遮罩：
 * 将窗口亮度临时压低至最低（0.01f），屏幕呈纯黑息屏感但前台录制照常持续。
 * 双击或长按屏幕即可退出遮罩恢复原亮度。
 */
@Composable
fun BlackoutPrivacyOverlay(
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    var showHint by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        delay(2200L)
        showHint = false
    }

    DisposableEffect(Unit) {
        val activity = context as? Activity
        val window = activity?.window
        val originalBrightness = window?.attributes?.screenBrightness
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window != null) {
            val params = window.attributes
            params.screenBrightness = 0.01f
            window.attributes = params
        }
        onDispose {
            if (window != null) {
                val params = window.attributes
                params.screenBrightness = originalBrightness
                window.attributes = params
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onExit() },
                    onLongPress = { onExit() },
                    onTap = { showHint = true },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (showHint) {
            LaunchedEffect(showHint) {
                delay(2000L)
                showHint = false
            }
            Text(
                text = stringResource(R.string.ui_recorder_blackout_exitHint),
                color = Color(0x44FFFFFF),
                fontSize = 12.sp,
                modifier = Modifier.padding(24.dp),
            )
        }
    }
}
