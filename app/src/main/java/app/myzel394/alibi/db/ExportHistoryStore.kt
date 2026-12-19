package app.myzel394.alibi.db

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
data class ExportHistoryItem(
    val id: String = UUID.randomUUID().toString(),
    val uriString: String,
    val folderUriString: String? = null,
    val fileName: String,
    val mimeType: String,
    val isVideo: Boolean,
    val durationMs: Long? = null,
    val sizeBytes: Long = 0L,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val exportMode: String = "ASK_EVERY_TIME",
    val bookmarkCount: Int = 0,
)

object ExportHistoryStore {
    private const val TAG = "ExportHistoryStore"
    private const val FILE_NAME = "export_history.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()

    private fun historyFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun loadAll(context: Context): List<ExportHistoryItem> = synchronized(lock) {
        val file = historyFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<ExportHistoryItem>>(file.readText())
                .sortedByDescending { it.createdAtEpochMs }
        }.onFailure { err ->
            Log.w(TAG, "Failed to read export history: ${err.message}")
        }.getOrDefault(emptyList())
    }

    private fun saveAll(context: Context, items: List<ExportHistoryItem>) {
        val file = historyFile(context)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        runCatching {
            tmp.writeText(json.encodeToString(items.sortedByDescending { it.createdAtEpochMs }))
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.onFailure { err ->
            Log.e(TAG, "Failed to persist export history", err)
            runCatching { tmp.delete() }
        }
    }

    fun recordExport(context: Context, item: ExportHistoryItem): List<ExportHistoryItem> =
        synchronized(lock) {
            val current = loadAll(context).toMutableList()
            current.removeAll { it.uriString == item.uriString }
            current.add(0, item)
            // 最多保留最近 500 条索引
            val trimmed = current.take(500)
            saveAll(context, trimmed)
            trimmed
        }

    fun removeEntry(
        context: Context,
        id: String,
        deletePhysicalFile: Boolean,
    ): List<ExportHistoryItem> = synchronized(lock) {
        val current = loadAll(context).toMutableList()
        val target = current.find { it.id == id }
        if (target != null && deletePhysicalFile) {
            deleteUriQuietly(context, target.uriString.toUri())
        }
        current.removeAll { it.id == id }
        saveAll(context, current)
        current
    }

    fun clearAll(
        context: Context,
        deletePhysicalFiles: Boolean,
    ): List<ExportHistoryItem> = synchronized(lock) {
        if (deletePhysicalFiles) {
            loadAll(context).forEach { item ->
                deleteUriQuietly(context, item.uriString.toUri())
            }
        }
        saveAll(context, emptyList())
        emptyList()
    }

    fun renameEntry(
        context: Context,
        id: String,
        newNameInput: String,
    ): Result<List<ExportHistoryItem>> = synchronized(lock) {
        val trimmed = newNameInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Name cannot be empty"))
        }
        val current = loadAll(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) {
            return Result.failure(NoSuchElementException("History item not found"))
        }
        val item = current[idx]
        val oldExt = item.fileName.substringAfterLast('.', "")
        val finalName = if (oldExt.isNotEmpty() && !trimmed.contains('.')) {
            "$trimmed.$oldExt"
        } else {
            trimmed
        }

        val uri = item.uriString.toUri()
        val renamedUri = tryRenamePhysicalFile(context, uri, finalName)
            ?: return Result.failure(IllegalStateException("System denied renaming file"))

        current[idx] = item.copy(
            fileName = finalName,
            uriString = renamedUri.toString(),
        )
        saveAll(context, current)
        Result.success(current)
    }

    fun cleanupMissingEntries(context: Context): List<ExportHistoryItem> = synchronized(lock) {
        val current = loadAll(context)
        val alive = current.filter { item -> isUriAccessible(context, item.uriString.toUri()) }
        if (alive.size != current.size) {
            saveAll(context, alive)
        }
        alive
    }

    fun isUriAccessible(context: Context, uri: Uri): Boolean {
        return runCatching {
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).exists() } ?: false
                "content" -> {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun deleteUriQuietly(context: Context, uri: Uri) {
        runCatching {
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).delete() }
                "content" -> {
                    val doc = DocumentFile.fromSingleUri(context, uri)
                    if (doc != null && doc.exists() && doc.canWrite() && doc.delete()) {
                        return
                    }
                    context.contentResolver.delete(uri, null, null)
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to delete file $uri: ${err.message}")
        }
    }

    private fun tryRenamePhysicalFile(context: Context, uri: Uri, newName: String): Uri? {
        return runCatching {
            when (uri.scheme) {
                "file" -> {
                    val src = uri.path?.let { File(it) } ?: return null
                    val dest = File(src.parentFile, newName)
                    if (src.renameTo(dest)) Uri.fromFile(dest) else null
                }
                "content" -> {
                    // 优先尝试 MediaStore DISPLAY_NAME 更新（Android 10+ 公共媒体库）
                    if (uri.authority == MediaStore.AUTHORITY) {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                        }
                        val updated = context.contentResolver.update(uri, values, null, null)
                        if (updated > 0) return uri
                    }
                    // 其次尝试 SAF DocumentFile.renameTo
                    val doc = DocumentFile.fromSingleUri(context, uri)
                    if (doc != null && doc.renameTo(newName)) {
                        return doc.uri
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        // 最后 fallback：重新查询是否已支持
                        null
                    } else null
                }
                else -> null
            }
        }.getOrNull()
    }
}
