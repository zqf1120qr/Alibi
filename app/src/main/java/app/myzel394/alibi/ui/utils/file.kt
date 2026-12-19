package app.myzel394.alibi.ui.utils

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

@Composable
fun rememberFileSaverDialog(
    mimeType: String,
    onCopyStart: () -> Unit = {},
    onError: (Throwable) -> Unit = {},
    callback: (Uri?) -> Unit = {},
): ((File, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var filePath by rememberSaveable { mutableStateOf<String?>(null) }

    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mimeType)) { uri ->
            val pendingPath = filePath
            filePath = null

            if (uri == null) {
                callback(null)
                return@rememberLauncherForActivityResult
            }

            if (pendingPath == null) {
                val error = IllegalStateException("Pending file path was lost before save completion")
                Log.e("FileSaverDialog", "Failed to save file: pendingPath is null", error)
                onError(error)
                return@rememberLauncherForActivityResult
            }

            scope.launch(Dispatchers.IO) {
                withContext(Dispatchers.Main) {
                    onCopyStart()
                }
                try {
                    val sourceFile = File(pendingPath)
                    if (!sourceFile.exists()) {
                        throw FileNotFoundException("Source file does not exist: $pendingPath")
                    }
                    val outputStream = context.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Failed to open output stream for $uri")
                    outputStream.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        callback(uri)
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Log.e("FileSaverDialog", "Failed to copy file to $uri", error)
                    withContext(Dispatchers.Main) {
                        onError(error)
                    }
                }
            }
        }

    return { file, name ->
        filePath = file.absolutePath
        launcher.launch(name)
    }
}

@Composable
fun rememberFileSelectorDialog(
    callback: (Uri) -> Unit
): ((String) -> Unit) {
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (it != null) {
                callback(it)
            }
        }

    return { mimeType ->
        launcher.launch(arrayOf(mimeType))
    }
}

@Composable
fun rememberFolderSelectorDialog(
    callback: (Uri?) -> Unit
): (() -> Unit) {
    val launcher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {
            if (it.resultCode == Activity.RESULT_OK) {
                val uri = it.data?.data

                callback(uri)
            }
        }

    return {
        launcher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        })
    }
}
