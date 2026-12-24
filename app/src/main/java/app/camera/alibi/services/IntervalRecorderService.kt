package app.camera.alibi.services

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.camera.alibi.MainActivity
import app.camera.alibi.NotificationHelper
import app.camera.alibi.R
import app.camera.alibi.dataStore
import app.camera.alibi.db.AppSettings
import app.camera.alibi.db.ExportHistoryItem
import app.camera.alibi.db.ExportHistoryStore
import app.camera.alibi.db.RecordingBookmark
import app.camera.alibi.db.RecordingInformation
import app.camera.alibi.enums.RecorderState
import app.camera.alibi.helpers.BatchesFolder
import app.camera.alibi.helpers.RecordingExporter
import app.camera.alibi.helpers.SegmentExportFilter
import app.camera.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

abstract class IntervalRecorderService<I, B : BatchesFolder> :
    RecorderService() {
    protected var counter = 0L
        private set

    fun getActiveSegmentIndex(): Long = counter

    // Tracks the index of the currently locked file
    @Volatile
    private var lockedIndex: Long? = null
    private val lockGuard = Any()
    private val durationGuard = Any()
    private val bookmarkGuard = Any()
    private var accumulatedRecordedDurationMs: Long = 0L
    private var activeSegmentStartedElapsedMs: Long? = null
    private val bookmarkedSegments = LinkedHashSet<Long>()
    private val bookmarks = mutableListOf<RecordingBookmark>()
    private val lowBatteryTriggered = AtomicBoolean(false)
    private var batteryReceiverRegistered = false

    var onBookmarkAdded: ((Int) -> Unit)? = null
    var onLowBatteryAutoStopped: (() -> Unit)? = null

    protected open val runtimeKind: RecorderRuntimeState.ActiveKind = RecorderRuntimeState.ActiveKind.NONE

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            if (!::settings.isInitialized) return
            val threshold = settings.autoSaveLowBatteryPercent ?: return
            if (state != RecorderState.RECORDING && state != RecorderState.PAUSED) return
            if (lowBatteryTriggered.get()) return

            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (isCharging || level < 0) return

            val pct = (level * 100) / scale
            if (pct <= threshold && lowBatteryTriggered.compareAndSet(false, true)) {
                Log.w("IntervalRecorderService", "Low battery ($pct% <= $threshold%), auto-saving and stopping")
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { startNewCycleAndAwait() }
                    val saved = saveCurrentBufferInBackground(isLowBatteryStop = true)
                    if (saved) {
                        runCatching { stopRecording() }
                        runCatching { destroy() }
                        onLowBatteryAutoStopped?.invoke()
                    }
                }
            }
        }
    }

    lateinit var settings: AppSettings

    private lateinit var cycleTimer: ScheduledExecutorService

    abstract var batchesFolder: B

    var onBatchesFolderNotAccessible: () -> Unit = {}

    abstract fun getRecordingInformation(): I

    open fun getRecoverableRecordingInformation(): I = getRecordingInformation()

    protected fun persistLastRecordingSnapshot() {
        val info = runCatching { getRecoverableRecordingInformation() }.getOrNull() ?: return
        if (info !is RecordingInformation) return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                applicationContext.dataStore.updateData { current ->
                    current.setLastRecording(info)
                }
            }
        }
    }

    protected suspend fun persistLastRecordingSnapshotBlocking() {
        val info = runCatching { getRecoverableRecordingInformation() }.getOrNull() ?: return
        if (info !is RecordingInformation) return
        runCatching {
            applicationContext.dataStore.updateData { current ->
                current.setLastRecording(info)
            }
        }
    }

    // When saving the recording, the files should be locked.
    // This prevents the service from deleting the currently available files, so that
    // they can be safely used to save the recording.
    // Once finished, make sure to unlock the files using `unlockFiles`.
    fun lockFiles() {
        synchronized(lockGuard) {
            lockedIndex = counter
        }
    }

    // Unlocks and deletes the files that were locked using `lockFiles`.
    fun unlockFiles(cleanupFiles: Boolean = false) {
        synchronized(lockGuard) {
            val locked = lockedIndex
            lockedIndex = null

            computeUnlockCleanupRange(locked, cleanupFiles)?.let { range ->
                batchesFolder.deleteRecordings(range)
            }

            deleteOldRecordings()
        }
    }

    // Make overrideable
    open fun startNewCycle() {
        counter += 1
        deleteOldRecordings()
        persistLastRecordingSnapshot()
    }

    open suspend fun startNewCycleAndAwait() {
        startNewCycle()
    }

    private fun createTimer() {
        if (::cycleTimer.isInitialized) {
            cycleTimer.shutdownNow()
        }
        cycleTimer = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleAtFixedRate(
                ::startNewCycle,
                0,
                settings.intervalDuration,
                TimeUnit.MILLISECONDS
            )
        }
    }

    protected fun markSegmentStarted() {
        synchronized(durationGuard) {
            activeSegmentStartedElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    protected fun markSegmentEnded(actualDurationMs: Long? = null) {
        synchronized(durationGuard) {
            val startedAt = activeSegmentStartedElapsedMs
            activeSegmentStartedElapsedMs = null
            val delta = when {
                actualDurationMs != null && actualDurationMs > 0L -> actualDurationMs
                startedAt != null -> (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                else -> 0L
            }
            accumulatedRecordedDurationMs += delta
        }
    }

    protected fun getEffectiveRecordedDurationMs(): Long {
        return synchronized(durationGuard) {
            val activeDelta = activeSegmentStartedElapsedMs?.let {
                (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
            } ?: 0L
            accumulatedRecordedDurationMs + activeDelta
        }
    }

    fun addBookmarkAtCurrentSegment(): RecordingBookmark {
        val bookmark = synchronized(bookmarkGuard) {
            val targetIdx = counter.coerceAtLeast(0L)
            bookmarkedSegments.add(targetIdx)
            val entry = RecordingBookmark(
                segmentIndex = targetIdx,
                timestampEpochMs = System.currentTimeMillis(),
                elapsedMs = getEffectiveRecordedDurationMs(),
            )
            bookmarks.add(entry)
            entry
        }
        val count = getBookmarkCount()
        RecorderRuntimeState.update(runtimeKind, state, count)
        onBookmarkAdded?.invoke(count)
        persistLastRecordingSnapshot()
        showAlertNotification(
            title = getString(R.string.notification_bookmark_added_title),
            message = getString(R.string.notification_bookmark_added_message, count),
        )
        return bookmark
    }

    fun getBookmarkedSegmentsSnapshot(): Set<Long> = synchronized(bookmarkGuard) {
        bookmarkedSegments.toSet()
    }

    fun getBookmarksSnapshot(): List<RecordingBookmark> = synchronized(bookmarkGuard) {
        bookmarks.toList()
    }

    fun getBookmarkCount(): Int = synchronized(bookmarkGuard) {
        bookmarkedSegments.size
    }

    override fun onBookmarkRequested() {
        if (state == RecorderState.RECORDING || state == RecorderState.PAUSED) {
            addBookmarkAtCurrentSegment()
        }
    }

    override fun onSaveNowRequested() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { startNewCycleAndAwait() }
            saveCurrentBufferInBackground(isLowBatteryStop = false)
        }
    }

    @SuppressLint("MissingPermission")
    protected fun showAlertNotification(title: String, message: String) {
        if (!PermissionHelper.hasNotificationPermission(this)) return
        val alert = getNotificationHelper().buildStatusAlertNotification(title, message) ?: return
        runCatching {
            NotificationManagerCompat.from(this).notify(
                NotificationHelper.RECORDER_ALERT_NOTIFICATION_ID + 1,
                alert,
            )
        }
    }

    /**
     * 后台直接导出当前缓冲（通知栏/QS 磁贴/低电量自动保存共用）。
     * 若用户配置为“每次询问”，自动拉起 MainActivity 弹窗供用户选择位置。
     */
    suspend fun saveCurrentBufferInBackground(isLowBatteryStop: Boolean = false): Boolean {
        if (!::settings.isInitialized) return false
        return try {
            lockFiles()
            val info = getRecordingInformation()
            if (info !is RecordingInformation) return false
            val fileName = batchesFolder.getName(info.recordingStart, info.fileExtension)
            batchesFolder.concatenate(
                recording = info,
                filenameFormat = settings.filenameFormat,
                fileName = fileName,
            )
            val isVideo = info.type == RecordingInformation.Type.VIDEO
            val mimeType = if (isVideo) {
                settings.videoRecorderSettings.getMimeType()
            } else {
                settings.audioRecorderSettings.getMimeType()
            }
            val mergedFile = batchesFolder.asInternalGetOutputFile(fileName)
            when (val result = RecordingExporter.exportMergedFile(
                context = this,
                sourceFile = mergedFile,
                fileName = fileName,
                mimeType = mimeType,
                isVideo = isVideo,
                settings = settings,
            )) {
                is RecordingExporter.ExportResult.Exported -> {
                    ExportHistoryStore.recordExport(
                        context = this,
                        item = ExportHistoryItem(
                            uriString = result.uri.toString(),
                            folderUriString = result.folderUri?.toString(),
                            fileName = fileName,
                            mimeType = mimeType,
                            isVideo = isVideo,
                            durationMs = info.getFullDuration().takeIf { it > 0L },
                            sizeBytes = mergedFile.length(),
                            exportMode = result.mode.name,
                            bookmarkCount = info.bookmarkedSegments.size,
                        ),
                    )
                    if (isLowBatteryStop) {
                        showAlertNotification(
                            getString(R.string.notification_lowBattery_saved_title),
                            getString(R.string.notification_lowBattery_saved_message, fileName),
                        )
                    } else {
                        showAlertNotification(
                            getString(R.string.notification_saveNow_success_title),
                            fileName,
                        )
                    }
                    true
                }

                is RecordingExporter.ExportResult.RequiresManualSave -> {
                    val launchIntent = Intent(this, MainActivity::class.java).apply {
                        action = MainActivity.ACTION_QUICK_SAVE
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(launchIntent)
                    false
                }
            }
        } catch (error: Exception) {
            Log.e("IntervalRecorderService", "Background save failed", error)
            showAlertNotification(
                getString(R.string.ui_recorder_error_save_title),
                error.localizedMessage ?: error::class.java.simpleName,
            )
            false
        } finally {
            unlockFiles(false)
        }
    }

    override fun start() {
        counter = 0L
        lockedIndex = null
        lowBatteryTriggered.set(false)
        synchronized(bookmarkGuard) {
            bookmarkedSegments.clear()
            bookmarks.clear()
        }
        synchronized(durationGuard) {
            accumulatedRecordedDurationMs = 0L
            activeSegmentStartedElapsedMs = null
        }
        super.start()

        if (!batteryReceiverRegistered) {
            runCatching {
                registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                batteryReceiverRegistered = true
            }
        }
        RecorderRuntimeState.update(runtimeKind, RecorderState.RECORDING, 0)

        batchesFolder.initFolders()

        if (!batchesFolder.checkIfFolderIsAccessible()) {
            onBatchesFolderNotAccessible()

            throw AvoidErrorDialogError()
        }

        createTimer()
        persistLastRecordingSnapshot()
    }

    override fun pause() {
        super.pause()
        RecorderRuntimeState.update(runtimeKind, RecorderState.PAUSED, getBookmarkCount())
        if (::cycleTimer.isInitialized) {
            cycleTimer.shutdown()
        }
    }

    override fun resume() {
        super.resume()
        RecorderRuntimeState.update(runtimeKind, RecorderState.RECORDING, getBookmarkCount())
        createTimer()
        persistLastRecordingSnapshot()
    }

    override suspend fun stop() {
        if (::cycleTimer.isInitialized) {
            cycleTimer.shutdownNow()
        }
        if (batteryReceiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            batteryReceiverRegistered = false
        }
        RecorderRuntimeState.clearIfMatches(runtimeKind)
        batchesFolder.cleanup()
        super.stop()
    }

    override fun onDestroy() {
        if (::cycleTimer.isInitialized) {
            cycleTimer.shutdownNow()
        }
        if (batteryReceiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            batteryReceiverRegistered = false
        }
        RecorderRuntimeState.clearIfMatches(runtimeKind)
        counter = 0L
        lockedIndex = null
        super.onDestroy()
    }

    fun clearAllRecordings() {
        batchesFolder.deleteRecordings()
    }

    private fun deleteOldRecordings() {
        synchronized(lockGuard) {
            val range = computeDeletionRange(
                counter = counter,
                maxDuration = settings.maxDuration,
                intervalDuration = settings.intervalDuration,
                lockedIndex = lockedIndex,
            ) ?: return

            val protectedIndices = getBookmarkedSegmentsSnapshot()
            if (protectedIndices.isEmpty()) {
                batchesFolder.deleteRecordings(range)
            } else {
                val deletable = SegmentExportFilter.filterDeletableIndices(range, protectedIndices)
                deletable.forEach { idx ->
                    batchesFolder.deleteRecordings(idx..idx)
                }
            }
        }
    }

    companion object {
        fun computeDeletionRange(
            counter: Long,
            maxDuration: Long,
            intervalDuration: Long,
            lockedIndex: Long?,
        ): LongRange? {
            if (lockedIndex != null || intervalDuration <= 0L) {
                return null
            }

            val timeMultiplier = maxDuration / intervalDuration
            val deleteBefore = counter - timeMultiplier

            if (deleteBefore <= 0L) {
                return null
            }

            return 0L until deleteBefore
        }

        fun computeUnlockCleanupRange(
            lockedIndex: Long?,
            cleanupFiles: Boolean,
        ): LongRange? {
            if (!cleanupFiles || lockedIndex == null || lockedIndex <= 0L) {
                return null
            }
            return 0L until lockedIndex
        }
    }
}