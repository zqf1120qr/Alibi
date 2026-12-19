package app.myzel394.alibi.helpers

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.ui.utils.PermissionHelper
import java.io.File
import java.io.IOException

object RecordingExporter {

    sealed class ExportResult {
        data class Exported(
            val uri: Uri,
            val folderUri: Uri? = null,
            val mimeType: String,
            val mode: AppSettings.ExportMode,
        ) : ExportResult()

        data class RequiresManualSave(
            val fallbackReason: FallbackReason? = null,
        ) : ExportResult()
    }

    enum class FallbackReason {
        CUSTOM_FOLDER_INACCESSIBLE,
        STORAGE_PERMISSION_MISSING,
    }

    fun resolveUniqueFileName(desiredName: String, existingNames: Set<String>): String {
        if (desiredName !in existingNames) {
            return desiredName
        }
        val dotIndex = desiredName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) desiredName.substring(0, dotIndex) else desiredName
        val extension = if (dotIndex > 0) desiredName.substring(dotIndex) else ""

        var index = 1
        while (true) {
            val candidate = "$baseName ($index)$extension"
            if (candidate !in existingNames) {
                return candidate
            }
            index += 1
        }
    }

    fun exportMergedFile(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        isVideo: Boolean,
        settings: AppSettings,
    ): ExportResult {
        val mode = settings.resolveExportMode()
        return when (mode) {
            AppSettings.ExportMode.ASK_EVERY_TIME -> {
                ExportResult.RequiresManualSave(null)
            }

            AppSettings.ExportMode.CUSTOM_FOLDER -> {
                exportToCustomFolder(
                    context = context,
                    sourceFile = sourceFile,
                    fileName = fileName,
                    mimeType = mimeType,
                    folderUriString = settings.resolveExportFolderUri(),
                )
            }

            AppSettings.ExportMode.MEDIA_STORE -> {
                exportToMediaStore(
                    context = context,
                    sourceFile = sourceFile,
                    fileName = fileName,
                    mimeType = mimeType,
                    isVideo = isVideo,
                )
            }
        }
    }

    private fun exportToCustomFolder(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        folderUriString: String?,
    ): ExportResult {
        if (folderUriString.isNullOrBlank()) {
            return ExportResult.RequiresManualSave(FallbackReason.CUSTOM_FOLDER_INACCESSIBLE)
        }

        val folderUri = runCatching { folderUriString.toUri() }.getOrNull()
            ?: return ExportResult.RequiresManualSave(FallbackReason.CUSTOM_FOLDER_INACCESSIBLE)

        if (!BatchesFolder.canAccessFolder(context, folderUri)) {
            return ExportResult.RequiresManualSave(FallbackReason.CUSTOM_FOLDER_INACCESSIBLE)
        }

        val treeDoc = DocumentFile.fromTreeUri(context, folderUri)
            ?: return ExportResult.RequiresManualSave(FallbackReason.CUSTOM_FOLDER_INACCESSIBLE)

        val existingNames = treeDoc.listFiles().mapNotNull { it.name }.toSet()
        val uniqueName = resolveUniqueFileName(fileName, existingNames)
        val targetDoc = treeDoc.createFile(mimeType, uniqueName)
            ?: throw IOException("Failed to create target document in $folderUri")

        try {
            val outputStream = context.contentResolver.openOutputStream(targetDoc.uri)
                ?: throw IOException("Failed to open output stream for ${targetDoc.uri}")
            outputStream.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out)
                }
            }
        } catch (error: Exception) {
            runCatching { targetDoc.delete() }
            throw error
        }

        return ExportResult.Exported(
            uri = targetDoc.uri,
            folderUri = folderUri,
            mimeType = mimeType,
            mode = AppSettings.ExportMode.CUSTOM_FOLDER,
        )
    }

    private fun exportToMediaStore(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        isVideo: Boolean,
    ): ExportResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collectionUri = if (isVideo) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            val relativePath = if (isVideo) {
                "${VideoBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH}/Alibi"
            } else {
                "${AudioBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH}/Alibi"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val itemUri = context.contentResolver.insert(collectionUri, values)
                ?: throw IOException("Failed to insert MediaStore entry for $fileName")

            try {
                val outputStream = context.contentResolver.openOutputStream(itemUri)
                    ?: throw IOException("Failed to open MediaStore output stream for $itemUri")
                outputStream.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                }

                val publishValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(itemUri, publishValues, null, null)
            } catch (error: Exception) {
                runCatching { context.contentResolver.delete(itemUri, null, null) }
                throw error
            }

            return ExportResult.Exported(
                uri = itemUri,
                folderUri = null,
                mimeType = mimeType,
                mode = AppSettings.ExportMode.MEDIA_STORE,
            )
        } else {
            if (!PermissionHelper.hasGranted(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                return ExportResult.RequiresManualSave(FallbackReason.STORAGE_PERMISSION_MISSING)
            }

            val baseDir = Environment.getExternalStoragePublicDirectory(
                if (isVideo) {
                    VideoBatchesFolder.BASE_LEGACY_STORAGE_FOLDER
                } else {
                    AudioBatchesFolder.BASE_LEGACY_STORAGE_FOLDER
                }
            )
            val targetDir = File(baseDir, "Alibi").apply { mkdirs() }
            val existingNames = targetDir.list()?.toSet() ?: emptySet()
            val uniqueName = resolveUniqueFileName(fileName, existingNames)
            val destFile = File(targetDir, uniqueName)

            sourceFile.inputStream().use { input ->
                destFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            }

            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null,
            )

            return ExportResult.Exported(
                uri = Uri.fromFile(destFile),
                folderUri = null,
                mimeType = mimeType,
                mode = AppSettings.ExportMode.MEDIA_STORE,
            )
        }
    }
}
