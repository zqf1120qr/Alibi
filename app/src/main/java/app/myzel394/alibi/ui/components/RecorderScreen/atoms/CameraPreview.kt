package app.myzel394.alibi.ui.components.RecorderScreen.atoms

import android.util.Log
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.myzel394.alibi.ui.utils.getCameraProvider

@Composable
fun CameraPreview(
    modifier: Modifier,
    cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var boundPreview by remember { mutableStateOf<Preview?>(null) }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    LaunchedEffect(previewView, cameraSelector, lifecycleOwner) {
        val view = previewView ?: return@LaunchedEffect
        try {
            val cameraProvider = context.getCameraProvider()
            boundProvider = cameraProvider

            // 仅解绑当前预览用例，禁止使用 unbindAll() 以免误杀后台录像用例
            boundPreview?.let { previous ->
                runCatching { cameraProvider.unbind(previous) }
            }

            val previewUseCase = Preview.Builder()
                .build()
                .also { it.setSurfaceProvider(view.surfaceProvider) }

            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                cameraSelector,
                previewUseCase
            )
            boundPreview = previewUseCase
        } catch (ex: Exception) {
            Log.e("CameraPreview", "Use case binding failed", ex)
        }
    }

    DisposableEffect(lifecycleOwner) {
        onDispose {
            val provider = boundProvider
            val preview = boundPreview
            if (provider != null && preview != null) {
                runCatching { provider.unbind(preview) }
            }
            boundPreview = null
        }
    }

    Box(modifier = modifier) {
        // Video preview
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }.also { view ->
                    previewView = view
                }
            },
        )
    }
}
