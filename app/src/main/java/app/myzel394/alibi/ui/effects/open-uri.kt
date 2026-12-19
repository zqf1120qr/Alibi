package app.myzel394.alibi.ui.effects

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
fun rememberOpenUri(): (uri: Uri, mimeType: String?) -> Unit {
    val context = LocalContext.current

    fun launchWithChooser(intent: Intent): Boolean {
        val resolved = context.packageManager.queryIntentActivities(
            intent,
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        if (resolved.isEmpty()) {
            return false
        }
        return runCatching {
            context.startActivity(Intent.createChooser(intent, null))
        }.isSuccess
    }

    // HyperOS / MIUI 等国产系统在禁用目录 ACTION_VIEW 时，通过 OPEN_DOCUMENT 定位目录并可直接点击播放所选文件
    val fallbackDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val pickedUri = result.data?.data ?: return@rememberLauncherForActivityResult
            val pickedMime = context.contentResolver.getType(pickedUri) ?: "*/*"
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(pickedUri, pickedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!launchWithChooser(viewIntent)) {
                runCatching { context.startActivity(viewIntent) }
            }
        }
    }

    return fun(uri: Uri, mimeType: String?) {
        if (mimeType != null) {
            val fileIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!launchWithChooser(fileIntent)) {
                runCatching { context.startActivity(Intent.createChooser(fileIntent, null)) }
            }
            return
        }

        val targetUri = if (DocumentsContract.isTreeUri(uri)) {
            runCatching {
                DocumentsContract.buildDocumentUriUsingTree(
                    uri,
                    DocumentsContract.getTreeDocumentId(uri),
                )
            }.getOrElse { uri }
        } else {
            uri
        }

        val documentsUiPackages = setOf(
            "com.google.android.documentsui",
            "com.android.documentsui",
        )

        val dirIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(targetUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val dirResolved = context.packageManager.queryIntentActivities(
            dirIntent,
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        // 优先直接拉起 Android 原生文件管理（DocumentsUI），避免系统选择器混入声明了 */* 的无关应用
        val documentsUiMatch = dirResolved.firstOrNull {
            it.activityInfo.packageName in documentsUiPackages
        }
        if (documentsUiMatch != null) {
            val directIntent = Intent(dirIntent).apply {
                setPackage(documentsUiMatch.activityInfo.packageName)
            }
            if (runCatching { context.startActivity(directIntent) }.isSuccess) {
                return
            }
        }

        val directoryCandidates = listOf(
            dirIntent,
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, "resource/folder")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
        )

        for (candidate in directoryCandidates) {
            if (launchWithChooser(candidate)) {
                return
            }
        }

        // 若系统文件管理/MT管理器未注册 SAF 目录 ACTION_VIEW，则以目标目录为初始路径打开系统文件选择器
        val openDocIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, targetUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (runCatching { fallbackDocumentLauncher.launch(openDocIntent) }.isSuccess) {
            return
        }

        runCatching {
            context.packageManager.getLaunchIntentForPackage("com.android.fileexplorer")?.let {
                context.startActivity(it)
            }
        }
    }
}

