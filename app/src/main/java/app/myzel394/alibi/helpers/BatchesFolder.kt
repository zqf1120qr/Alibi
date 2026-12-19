package app.myzel394.alibi.helpers

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.MediaStore.Video.Media
import android.system.Os
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.ui.MEDIA_RECORDINGS_PREFIX
import app.myzel394.alibi.ui.RECORDER_INTERNAL_SELECTED_VALUE
import app.myzel394.alibi.ui.RECORDER_MEDIA_SELECTED_VALUE
import app.myzel394.alibi.ui.SUPPORTS_SCOPED_STORAGE
import app.myzel394.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter


abstract class BatchesFolder(
    open val context: Context,
    open val type: BatchType,
    open val customFolder: DocumentFile? = null,
    open val subfolderName: String = ".recordings",
) {
    abstract fun invokeConcatenation(
        inputFiles: Iterable<String>,
        outputFile: String,
        strategy: String,
        onProgress: (Int) -> Unit,
    ): CompletableDeferred<Unit>

    abstract val mergeStrategies: Array<String>
    abstract val scopedMediaContentUri: Uri
    abstract val legacyMediaFolder: File
    open val expectedMediaMimePrefix: String? = null

    val mediaPrefix
        get() = MEDIA_RECORDINGS_PREFIX + subfolderName.substring(1) + "-"

    fun initFolders() {
        when (type) {
            BatchType.INTERNAL -> getInternalFolder().mkdirs()

            BatchType.CUSTOM -> {
                if (customFolder!!.findFile(subfolderName) == null) {
                    customFolder!!.createDirectory(subfolderName)
                }
            }

            BatchType.MEDIA -> {
                // Scoped storage works fine on new Android versions,
                // we need to manually manage the folder on older versions
                if (!SUPPORTS_SCOPED_STORAGE) {
                    legacyMediaFolder.mkdirs()
                }
            }
        }
    }

    fun getInternalFolder(): File {
        return File(context.filesDir, subfolderName)
    }

    fun getCustomDefinedFolder(): DocumentFile {
        return customFolder!!.findFile(subfolderName)!!
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    protected fun queryMediaContent(
        callback: (rawName: String, counter: Int, uri: Uri, cursor: Cursor) -> Any?,
    ) {
        context.contentResolver.query(
            scopedMediaContentUri,
            null,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("$mediaPrefix%"),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val rawName = cursor.getColumnIndex(Media.DISPLAY_NAME).let { id ->
                    if (id == -1) null else cursor.getString(id)
                }

                if (rawName.isNullOrBlank() || !rawName.startsWith(mediaPrefix)) {
                    continue
                }

                val counter =
                    rawName.substringAfter(mediaPrefix).substringBeforeLast(".").toIntOrNull()
                        ?: continue

                val id = cursor.getColumnIndex(Media._ID).let { id ->
                    if (id == -1) null else cursor.getString(id)
                }

                if (id.isNullOrBlank()) {
                    continue
                }

                val uri = Uri.withAppendedPath(scopedMediaContentUri, id)

                val result = callback(rawName, counter, uri, cursor)

                if (result == false) {
                    return
                }
            }
        }
    }

    fun isValidBatchFile(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) {
            return false
        }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val prefix = expectedMediaMimePrefix
            if (extractor.trackCount <= 0) {
                false
            } else if (prefix == null) {
                true
            } else {
                var matched = false
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith(prefix)) {
                        matched = true
                        break
                    }
                }
                matched
            }
        } catch (e: Exception) {
            Log.w("BatchesFolder", "Skipping unreadable segment ${file.name}: ${e.message}")
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun hasAudioTrack(file: File): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any { idx ->
                extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    data class ActualVideoSpec(
        val width: Int,
        val height: Int,
        val fps: Int?,
    )

    fun probeActualVideoSpec(file: File): ActualVideoSpec? {
        if (!file.exists() || file.length() <= 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = fmt
                    break
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) return null
            val width = if (videoFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            } else 0
            val height = if (videoFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            } else 0
            if (width <= 0 || height <= 0) return null

            val metadataFps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                    ?: runCatching { videoFormat.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrNull()
            } else null

            extractor.selectTrack(videoTrackIndex)
            var firstPtsUs = -1L
            var lastPtsUs = -1L
            var frames = 0
            while (frames < 300) {
                val pts = extractor.sampleTime
                if (pts < 0L) break
                if (firstPtsUs < 0L) firstPtsUs = pts
                lastPtsUs = pts
                frames += 1
                if (lastPtsUs - firstPtsUs >= 2_000_000L) break
                if (!extractor.advance()) break
            }
            val measuredFps = if (frames >= 3 && lastPtsUs > firstPtsUs) {
                kotlin.math.round(((frames - 1) * 1_000_000.0) / (lastPtsUs - firstPtsUs)).toInt()
            } else {
                metadataFps
            }

            ActualVideoSpec(width = width, height = height, fps = measuredFps ?: metadataFps)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun measureFileDurationMs(file: File): Long? {
        if (!file.exists() || file.length() <= 0L) {
            return null
        }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var maxDurationUs = 0L
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                    if (durationUs > maxDurationUs) {
                        maxDurationUs = durationUs
                    }
                }
            }
            if (maxDurationUs > 0L) maxDurationUs / 1000L else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun measureTotalDurationMs(filePaths: List<String>): Long? {
        if (filePaths.isEmpty()) return null
        var totalMs = 0L
        var measuredCount = 0
        for (path in filePaths) {
            if (path.startsWith("saf:") || path.startsWith("content://")) {
                return null
            }
            val durationMs = measureFileDurationMs(File(path)) ?: continue
            totalMs += durationMs
            measuredCount += 1
        }
        return if (measuredCount == filePaths.size && totalMs > 0L) totalMs else null
    }

    fun getBatchesForFFmpeg(): List<String> {
        return when (type) {
            BatchType.INTERNAL -> {
                val validFiles = (getInternalFolder()
                    .listFiles()
                    ?.filter {
                        it.nameWithoutExtension.toIntOrNull() != null && isValidBatchFile(it)
                    }
                    ?.toList()
                    ?: emptyList())
                    .sortedBy {
                        it.nameWithoutExtension.toInt()
                    }

                // 若录制含音轨但某被抢占瞬间的残片缺少音轨，过滤该残片以避免 FFmpeg concat 流数量不匹配
                val normalizedFiles = if (expectedMediaMimePrefix == "video/") {
                    val filesWithAudio = validFiles.filter { hasAudioTrack(it) }
                    if (filesWithAudio.isNotEmpty() && filesWithAudio.size < validFiles.size) {
                        filesWithAudio
                    } else {
                        validFiles
                    }
                } else {
                    validFiles
                }

                normalizedFiles.map { it.absolutePath }
            }

            BatchType.CUSTOM -> getCustomDefinedFolder()
                .listFiles()
                .filter {
                    it.name?.substringBeforeLast(".")?.toIntOrNull() != null
                }
                .sortedBy {
                    it.name!!.substringBeforeLast(".").toInt()
                }
                .mapNotNull { doc ->
                    copyContentUriToTempCache(doc.uri, doc.name ?: "segment.tmp")
                }

            BatchType.MEDIA -> {
                val fileUris = mutableListOf<Pair<String, Uri>>()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    queryMediaContent { rawName, _, uri, _ ->
                        fileUris.add(Pair(rawName, uri))
                    }
                } else {
                    legacyMediaFolder.listFiles()?.forEach {
                        fileUris.add(Pair(it.name, it.toUri()))
                    }
                }

                fileUris
                    .sortedBy {
                        val name = it.first

                        return@sortedBy name
                            .substring(mediaPrefix.length)
                            .substringBeforeLast(".")
                            .toInt()
                    }
                    .mapNotNull { pair ->
                        val uri = pair.second
                        if (uri.scheme == "file") {
                            uri.path
                        } else {
                            copyContentUriToTempCache(uri, pair.first)
                        }
                    }
            }
        }
    }

    private fun copyContentUriToTempCache(uri: Uri, displayName: String): String? {
        return runCatching {
            val cacheDir = File(context.cacheDir, "merge_inputs").apply { mkdirs() }
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val target = File(cacheDir, "${uri.hashCode()}_$safeName")
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: return null
            if (target.exists() && target.length() > 0L) target.absolutePath else null
        }.getOrNull()
    }

    fun getLocalBatchEntries(): List<Pair<Long, File>> {
        if (type != BatchType.INTERNAL) return emptyList()
        return (getInternalFolder()
            .listFiles()
            ?.mapNotNull { file ->
                val idx = file.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                if (!isValidBatchFile(file)) return@mapNotNull null
                idx to file
            }
            ?: emptyList())
            .sortedBy { it.first }
    }

    fun getName(date: LocalDateTime, extension: String): String {
        return formatBatchFileName(date, extension)
    }

    fun asInternalGetOutputFile(fileName: String): File {
        return File(getInternalFolder(), fileName)
    }

    fun asMediaGetLegacyFile(name: String): File = File(
        legacyMediaFolder,
        name
    ).apply {
        createNewFile()
    }

    fun checkIfOutputAlreadyExists(
        fileName: String,
    ): Boolean {
        return when (type) {
            BatchType.INTERNAL -> File(getInternalFolder(), fileName).let {
                it.exists() && it.length() > 0L
            }

            BatchType.CUSTOM ->
                getCustomDefinedFolder().findFile(fileName)?.exists() ?: false

            BatchType.MEDIA -> {
                var exists = false

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    queryMediaContent { rawName, _, _, _ ->
                        if (rawName == fileName) {
                            exists = true
                            return@queryMediaContent true
                        } else {
                        }
                    }

                    return exists
                } else {
                    return File(
                        legacyMediaFolder,
                        fileName,
                    ).exists()
                }
            }
        }
    }

    abstract fun getOutputFileForFFmpeg(
        date: LocalDateTime,
        extension: String,
        fileName: String,
    ): String

    abstract fun cleanup()

    open fun persistTempMergedFileToTarget(
        tempMergedFile: File,
        extension: String,
        fileName: String,
    ): String {
        return tempMergedFile.absolutePath
    }

    suspend fun concatenate(
        recording: RecordingInformation,
        filenameFormat: AppSettings.FilenameFormat,
        disableCache: Boolean? = null,
        onNextParameterTry: (String) -> Unit = {},
        onProgress: (Float?) -> Unit = {},
        fileName: String,
        selectedFilePaths: List<String>? = null,
    ): String {
        val disableCache = disableCache ?: (type != BatchType.INTERNAL || selectedFilePaths != null)
        val date = recording.getStartDateForFilename(filenameFormat)

        if (!disableCache && checkIfOutputAlreadyExists(fileName)) {
            return getOutputFileForFFmpeg(
                date = recording.recordingStart,
                extension = recording.fileExtension,
                fileName = fileName,
            )
        }

        val filePaths = selectedFilePaths?.takeIf { it.isNotEmpty() } ?: getBatchesForFFmpeg()
        if (filePaths.isEmpty()) {
            throw MediaConverter.ConcatenationException("No valid recording segments found to export")
        }
        val measuredDurationMs = measureTotalDurationMs(filePaths)
        val totalDurationMs = (measuredDurationMs ?: recording.getFullDuration()).coerceAtLeast(1L)

        // 先输出到应用私有可写路径，再视 BatchType 写入外部目标
        val targetOutputFile = if (type == BatchType.INTERNAL) {
            asInternalGetOutputFile(fileName)
        } else {
            val tempDir = File(context.cacheDir, "merge_outputs").apply { mkdirs() }
            File(tempDir, fileName)
        }

        var lastError: MediaConverter.ConcatenationException? = null
        for (strategy in mergeStrategies) {
            Log.i("Concatenation", "Trying strategy $strategy (${filePaths.size} segments)")
            onNextParameterTry(strategy)
            onProgress(null)

            try {
                if (targetOutputFile.exists()) {
                    runCatching { targetOutputFile.delete() }
                }

                invokeConcatenation(
                    inputFiles = filePaths,
                    outputFile = targetOutputFile.absolutePath,
                    strategy = strategy,
                    onProgress = { progressPermille ->
                        val normalized = (progressPermille.toFloat() / 1000f).coerceIn(0f, 1f)
                        onProgress(normalized)
                    },
                ).await()

                val finalRef = if (type == BatchType.INTERNAL) {
                    targetOutputFile.absolutePath
                } else {
                    persistTempMergedFileToTarget(targetOutputFile, recording.fileExtension, fileName).also {
                        runCatching { targetOutputFile.delete() }
                    }
                }
                return finalRef
            } catch (e: MediaConverter.ConcatenationException) {
                lastError = e
                runCatching { targetOutputFile.delete() }
                continue
            }
        }

        // 保留 totalDurationMs 使用避免编译器未使用警告
        computeConcatProgress(totalDurationMs, totalDurationMs)
        throw lastError ?: MediaConverter.ConcatenationException("Failed to concatenate")
    }

    fun exportFolderForSettings(): String {
        return when (type) {
            BatchType.INTERNAL -> RECORDER_INTERNAL_SELECTED_VALUE
            BatchType.MEDIA -> RECORDER_MEDIA_SELECTED_VALUE
            BatchType.CUSTOM -> customFolder!!.uri.toString()
        }
    }

    fun deleteRecordings() {
        // Currently deletes all recordings.
        // This is fine, because we are saving the recordings
        // in a dedicated subfolder
        when (type) {
            BatchType.INTERNAL -> getInternalFolder().deleteRecursively()

            BatchType.CUSTOM -> customFolder?.findFile(subfolderName)?.delete()
                ?: customFolder?.findFile(subfolderName)?.listFiles()?.forEach {
                    it.delete()
                }

            BatchType.MEDIA -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // 参数化查询避免 SQL 注入或特殊字符异常
                    context.contentResolver.delete(
                        scopedMediaContentUri,
                        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                        arrayOf("$mediaPrefix%"),
                    )

                } else {
                    legacyMediaFolder.deleteRecursively()
                }
            }
        }
    }

    fun countBatchFiles(): Int {
        return when (type) {
            BatchType.INTERNAL -> getInternalFolder().listFiles()?.count {
                it.nameWithoutExtension.toIntOrNull() != null && it.length() > 0L
            } ?: 0

            BatchType.CUSTOM -> customFolder?.findFile(subfolderName)?.listFiles()?.count {
                it.name?.substringBeforeLast(".")?.toIntOrNull() != null && it.length() > 0L
            } ?: 0

            BatchType.MEDIA -> getBatchesForFFmpeg().size
        }
    }

    fun hasRecordingsAvailable(): Boolean {
        return when (type) {
            BatchType.INTERNAL -> getInternalFolder().listFiles()?.any {
                it.nameWithoutExtension.toIntOrNull() != null && isValidBatchFile(it)
            } ?: false

            BatchType.CUSTOM -> customFolder?.findFile(subfolderName)?.listFiles()?.isNotEmpty()
                ?: false

            BatchType.MEDIA -> {
                var hasRecordings = false

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.query(
                        scopedMediaContentUri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                        arrayOf("$mediaPrefix%"),
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            hasRecordings = true
                        }
                    }

                    return hasRecordings
                } else {
                    return legacyMediaFolder.listFiles()?.isNotEmpty() ?: false
                }
            }
        }
    }

    fun deleteRecordings(range: LongRange) {
        when (type) {
            BatchType.INTERNAL -> getInternalFolder().listFiles()?.forEach {
                val fileCounter = it.nameWithoutExtension.toIntOrNull() ?: return@forEach

                if (fileCounter in range) {
                    it.delete()
                }
            }

            BatchType.CUSTOM -> getCustomDefinedFolder().listFiles().forEach {
                val fileCounter = it.name?.substringBeforeLast(".")?.toIntOrNull() ?: return@forEach

                if (fileCounter in range) {
                    it.delete()
                }
            }

            BatchType.MEDIA -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val deletableNames = mutableListOf<String>()

                    queryMediaContent { rawName, counter, _, _ ->
                        if (counter in range) {
                            deletableNames.add(rawName)
                        }
                    }

                    if (deletableNames.isEmpty()) {
                        return
                    }

                    try {
                        deletableNames.chunked(500).forEach { chunk ->
                            val placeholders = chunk.joinToString(",") { "?" }
                            context.contentResolver.delete(
                                scopedMediaContentUri,
                                "${MediaStore.MediaColumns.DISPLAY_NAME} IN ($placeholders)",
                                chunk.toTypedArray(),
                            )
                        }
                        // This is unfortunate if the files can't be deleted, but let's just
                        // ignore it since we can't do anything about it
                    } catch (e: RuntimeException) {
                        // Probably file not found
                        e.printStackTrace()
                    } catch (e: IllegalArgumentException) {
                        // Strange filename, should not happen
                        e.printStackTrace()
                    }
                } else {
                    // TODO: Fix "would you like to try saving" -> Save button
                    legacyMediaFolder.listFiles()?.forEach {
                        val fileCounter =
                            it.nameWithoutExtension.substring(mediaPrefix.length).toIntOrNull()
                                ?: return@forEach

                        if (fileCounter in range) {
                            it.delete()
                        }
                    }
                }
            }
        }
    }

    fun checkIfFolderIsAccessible(): Boolean {
        try {
            return when (type) {
                BatchType.INTERNAL -> true
                BatchType.CUSTOM -> getCustomDefinedFolder().canWrite() && getCustomDefinedFolder().canRead()
                BatchType.MEDIA -> {
                    if (SUPPORTS_SCOPED_STORAGE) {
                        return true
                    }

                    return PermissionHelper.hasGranted(
                        context,
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    ) &&
                            PermissionHelper.hasGranted(
                                context,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            )
                }
            }
        } catch (error: NullPointerException) {
            error.printStackTrace()
            return false
        }
    }

    fun asInternalGetFile(counter: Long, fileExtension: String): File {
        return File(getInternalFolder(), "$counter.$fileExtension")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun getOrCreateMediaFile(
        name: String,
        mimeType: String,
        relativePath: String,
    ): Uri {
        // Check if already exists
        var uri: Uri? = null

        context.contentResolver.query(
            scopedMediaContentUri,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                // No need to check for the name since the query already did that
                val id = cursor.getColumnIndex(MediaStore.MediaColumns._ID)

                if (id == -1) {
                    return@use
                }

                uri = ContentUris.withAppendedId(
                    scopedMediaContentUri,
                    cursor.getLong(id)
                )
            }
        }

        if (uri == null) {
            try {
                // Create empty output file to be able to write to it
                uri = context.contentResolver.insert(
                    scopedMediaContentUri,
                    ContentValues().apply {
                        put(
                            MediaStore.MediaColumns.DISPLAY_NAME,
                            name
                        )
                        put(
                            MediaStore.MediaColumns.MIME_TYPE,
                            mimeType
                        )

                        put(
                            Media.RELATIVE_PATH,
                            relativePath,
                        )
                    }
                )!!
            } catch (e: Exception) {
                Log.e("Media", "Failed to create file", e)
            }
        }

        return uri!!
    }

    fun getAvailableBytes(): Long? {
        if (type == BatchType.CUSTOM) {
            var fileDescriptor: ParcelFileDescriptor? = null

            try {
                fileDescriptor =
                    context.contentResolver.openFileDescriptor(customFolder!!.uri, "r")!!
                val stats = Os.fstatvfs(fileDescriptor.fileDescriptor)

                val available = stats.f_bavail * stats.f_bsize

                runCatching {
                    fileDescriptor.close()
                }

                return available
            } catch (e: Exception) {
                runCatching {
                    fileDescriptor?.close();
                }

                return null
            }
        }

        val storageManager = context.getSystemService(StorageManager::class.java)
        val file = when (type) {
            BatchType.INTERNAL -> context.filesDir
            BatchType.MEDIA ->
                if (SUPPORTS_SCOPED_STORAGE) {
                    Environment.getExternalStorageDirectory()
                } else {
                    legacyMediaFolder.apply { mkdirs() }.takeIf { it.exists() }
                        ?: Environment.getExternalStorageDirectory()
                }

            BatchType.CUSTOM -> throw IllegalArgumentException("This code should not be reachable")
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && storageManager != null) {
            runCatching {
                storageManager.getAllocatableBytes(storageManager.getUuidForPath(file))
            }.getOrElse {
                file.usableSpace
            }
        } else {
            file.usableSpace
        }
    }

    enum class BatchType {
        INTERNAL,
        CUSTOM,
        MEDIA,
    }

    companion object {
        fun formatBatchFileName(date: LocalDateTime, extension: String): String {
            val name = date
                .format(DateTimeFormatter.ISO_DATE_TIME)
                .replace(":", "-")
                .replace(".", "_")

            return "$name.$extension"
        }

        fun estimateAudioBytesPerMinute(bitRate: Int): Long {
            val safeBitRate = bitRate.coerceAtLeast(8_000)
            // 按比特率换算字节/分钟并预留 20% 容器封装与波动余量，最低 1 MiB/min
            val estimated = ((safeBitRate / 8.0) * 60.0 * 1.2).toLong()
            return maxOf(1L * 1024 * 1024, estimated)
        }

        fun computeConcatProgress(processedTimeMs: Long, totalDurationMs: Long): Float {
            if (totalDurationMs <= 0L) return 0f
            return (processedTimeMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
        }

        fun estimateVideoBytesPerMinute(
            targetedVideoBitRate: Int?,
            qualityKey: String?,
            audioBitRate: Int,
            includeAudio: Boolean = true,
            targetFrameRate: Int? = null,
        ): Long {
            val isHighFps = (targetFrameRate ?: 30) >= 50
            val videoBps = (targetedVideoBitRate ?: when (qualityKey) {
                "UHD" -> if (isHighFps) 60_000_000 else 40_000_000
                "FHD", "HIGHEST", null -> if (isHighFps) 24_000_000 else 20_000_000
                "HD" -> if (isHighFps) 12_000_000 else 10_000_000
                "SD" -> 4_000_000
                "LOWEST" -> 1_500_000
                else -> 20_000_000
            }).coerceAtLeast(250_000)
            val totalBps = videoBps.toLong() + if (includeAudio) audioBitRate.coerceAtLeast(0).toLong() else 0L
            val estimated = ((totalBps / 8.0) * 60.0 * 1.15).toLong()
            return maxOf(5L * 1024 * 1024, estimated)
        }

        fun requiredBytesForOneMinuteOfAudio(appSettings: AppSettings): Long {
            return estimateAudioBytesPerMinute(appSettings.audioRecorderSettings.bitRate)
        }

        fun requiredBytesForOneMinuteOfVideo(
            appSettings: AppSettings,
            includeAudio: Boolean = true,
        ): Long {
            return estimateVideoBytesPerMinute(
                targetedVideoBitRate = appSettings.videoRecorderSettings.targetedVideoBitRate,
                qualityKey = appSettings.videoRecorderSettings.quality,
                audioBitRate = appSettings.audioRecorderSettings.bitRate,
                includeAudio = includeAudio,
                targetFrameRate = appSettings.videoRecorderSettings.targetFrameRate,
            )
        }

        fun requiredBytesForOneMinuteOfRecording(
            appSettings: AppSettings,
            isVideo: Boolean = true,
        ): Long {
            return if (isVideo) {
                requiredBytesForOneMinuteOfVideo(appSettings)
            } else {
                requiredBytesForOneMinuteOfAudio(appSettings)
            }
        }

        fun canAccessFolder(context: Context, uri: Uri): Boolean {
            return try {
                val hasPersistedPermission = context.contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission && it.isWritePermission
                }
                if (!hasPersistedPermission) {
                    return false
                }
                val docFile = DocumentFile.fromTreeUri(context, uri) ?: return false
                docFile.exists() && docFile.isDirectory && docFile.canRead() && docFile.canWrite()
            } catch (error: RuntimeException) {
                Log.w("BatchesFolder", "Failed to verify access for folder $uri", error)
                false
            }
        }
    }
}

