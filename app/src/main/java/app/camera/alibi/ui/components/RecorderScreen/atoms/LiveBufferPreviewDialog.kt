package app.camera.alibi.ui.components.RecorderScreen.atoms

import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.camera.alibi.R
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

data class PreviewSegment(
    val index: Long,
    val file: File,
    val durationMs: Long,
)

/**
 * 纯 Kotlin 跨分片时间轴映射工具，将多个缓冲分片拼接为一条统一进度条。
 */
object BufferTimelineHelper {
    fun computeTotalDurationMs(durationsMs: List<Long>): Long {
        return durationsMs.sumOf { it.coerceAtLeast(0L) }
    }

    fun resolveGlobalPositionMs(
        durationsMs: List<Long>,
        itemIndex: Int,
        positionInItemMs: Long,
    ): Long {
        if (durationsMs.isEmpty()) return 0L
        val safeIndex = itemIndex.coerceIn(0, durationsMs.lastIndex)
        var offset = 0L
        for (i in 0 until safeIndex) {
            offset += durationsMs[i].coerceAtLeast(0L)
        }
        val itemDur = durationsMs[safeIndex].coerceAtLeast(0L)
        val clampedPos = if (itemDur > 0L) {
            positionInItemMs.coerceIn(0L, itemDur)
        } else {
            positionInItemMs.coerceAtLeast(0L)
        }
        return offset + clampedPos
    }

    fun resolveSeekTarget(
        durationsMs: List<Long>,
        globalPositionMs: Long,
    ): Pair<Int, Long> {
        if (durationsMs.isEmpty()) return 0 to 0L
        val total = computeTotalDurationMs(durationsMs)
        val target = globalPositionMs.coerceIn(0L, total)
        var acc = 0L
        for (i in durationsMs.indices) {
            val dur = durationsMs[i].coerceAtLeast(0L)
            if (target < acc + dur || i == durationsMs.lastIndex) {
                return i to (target - acc).coerceIn(0L, dur.coerceAtLeast(0L))
            }
            acc += dur
        }
        return durationsMs.lastIndex to 0L
    }

    fun computeDefaultStartPositionMs(
        totalDurationMs: Long,
        lookbackMs: Long = 10_000L,
    ): Long {
        if (totalDurationMs <= 0L) return 0L
        return (totalDurationMs - lookbackMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }
}

@OptIn(UnstableApi::class)
@Composable
fun LiveBufferPreviewDialog(
    isVideo: Boolean,
    segments: List<PreviewSegment>,
    isRefreshing: Boolean,
    onRefreshLatest: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val durations = remember(segments) { segments.map { it.durationMs.coerceAtLeast(0L) } }
    val totalDurationMs = remember(durations) { BufferTimelineHelper.computeTotalDurationMs(durations) }
    val segmentKey = remember(segments) {
        segments.joinToString("|") { "${it.index}:${it.file.absolutePath}:${it.file.length()}" }
    }

    // 默认不请求音频焦点，避免干扰后台音频/视频持续采集
    val player = remember(context) {
        ExoPlayer.Builder(context).build()
    }

    var isPlaying by remember { mutableStateOf(true) }
    var isMuted by remember { mutableStateOf(isVideo) }
    var globalPositionMs by remember { mutableLongStateOf(0L) }
    var speed by remember { mutableFloatStateOf(1.0f) }

    LaunchedEffect(player, isMuted) {
        player.volume = if (isMuted) 0f else 1f
    }

    LaunchedEffect(player, speed) {
        player.playbackParameters = PlaybackParameters(speed)
    }

    LaunchedEffect(player, segmentKey) {
        if (segments.isEmpty()) {
            player.stop()
            player.clearMediaItems()
            globalPositionMs = 0L
            return@LaunchedEffect
        }
        val items = segments.map { seg ->
            MediaItem.fromUri(Uri.fromFile(seg.file))
        }
        val startGlobal = BufferTimelineHelper.computeDefaultStartPositionMs(totalDurationMs)
        val (startIdx, startOffset) = BufferTimelineHelper.resolveSeekTarget(durations, startGlobal)
        player.setMediaItems(items, startIdx, startOffset)
        player.prepare()
        player.volume = if (isMuted) 0f else 1f
        player.playbackParameters = PlaybackParameters(speed)
        player.playWhenReady = true
        globalPositionMs = startGlobal
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, durations) {
        while (true) {
            if (segments.isNotEmpty()) {
                globalPositionMs = BufferTimelineHelper.resolveGlobalPositionMs(
                    durationsMs = durations,
                    itemIndex = player.currentMediaItemIndex,
                    positionInItemMs = player.currentPosition.coerceAtLeast(0L),
                )
            }
            delay(250L)
        }
    }

    fun seekGlobal(targetMs: Long) {
        if (segments.isEmpty()) return
        val clamped = targetMs.coerceIn(0L, totalDurationMs.coerceAtLeast(0L))
        val (idx, offset) = BufferTimelineHelper.resolveSeekTarget(durations, clamped)
        player.seekTo(idx, offset)
        globalPositionMs = clamped
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.ui_recorder_preview_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (segments.isNotEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.ui_recorder_preview_segments_info,
                                    segments.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (isRefreshing) {
                        Box(
                            modifier = Modifier.size(40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    } else {
                        IconButton(onClick = onRefreshLatest) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.ui_recorder_preview_refresh),
                            )
                        }
                    }

                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = null)
                    }
                }

                if (segments.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isRefreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_recorder_preview_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = onRefreshLatest) {
                                    Text(stringResource(R.string.ui_recorder_preview_refresh))
                                }
                            }
                        }
                    }
                } else {
                    if (isVideo) {
                        AndroidView(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f)
                                .background(Color.Black),
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                    useController = false
                                    this.player = player
                                }
                            },
                            update = { view ->
                                view.player = player
                            },
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.AudioFile,
                                contentDescription = null,
                                modifier = Modifier.size(56.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    val sliderMax = totalDurationMs.coerceAtLeast(1L).toFloat()
                    Slider(
                        value = globalPositionMs.coerceIn(0L, totalDurationMs.coerceAtLeast(1L)).toFloat(),
                        onValueChange = { newPos -> seekGlobal(newPos.toLong()) },
                        valueRange = 0f..sliderMax,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(formatPreviewTime(globalPositionMs), style = MaterialTheme.typography.bodySmall)
                        if (isVideo && isMuted) {
                            Text(
                                text = stringResource(R.string.ui_recorder_preview_muted_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(formatPreviewTime(totalDurationMs), style = MaterialTheme.typography.bodySmall)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { seekGlobal(globalPositionMs - 10_000L) }) {
                            Icon(Icons.Default.Replay10, contentDescription = null)
                        }
                        IconButton(
                            onClick = {
                                if (player.isPlaying) {
                                    player.pause()
                                } else {
                                    if (globalPositionMs >= totalDurationMs - 300L && totalDurationMs > 0L) {
                                        seekGlobal(0L)
                                    }
                                    player.play()
                                }
                            },
                        ) {
                            Icon(
                                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                        IconButton(onClick = { seekGlobal(globalPositionMs + 10_000L) }) {
                            Icon(Icons.Default.Forward10, contentDescription = null)
                        }
                        IconButton(onClick = { isMuted = !isMuted }) {
                            Icon(
                                if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = null,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(1.0f, 1.5f, 2.0f).forEach { candidate ->
                            FilterChip(
                                selected = speed == candidate,
                                onClick = { speed = candidate },
                                label = { Text("${candidate}x") },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatPreviewTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
