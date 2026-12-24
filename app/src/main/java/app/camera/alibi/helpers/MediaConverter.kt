package app.camera.alibi.helpers

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale

class MediaConverter {
    companion object {
        private const val TAG = "MediaConverter"
        private const val DEFAULT_SAMPLE_BUFFER_SIZE = 2 * 1024 * 1024 // 2 MiB，兼容 4K 关键帧
        private const val PROGRESS_POLL_INTERVAL_MS = 200L

        const val STRATEGY_NATIVE_LOSSLESS = "NATIVE_LOSSLESS"
        const val STRATEGY_MEDIA3_TRANSFORMER = "MEDIA3_TRANSFORMER"

        private val AMR_NB_HEADER = "#!AMR\n".toByteArray(Charsets.US_ASCII)
        private val AMR_WB_HEADER = "#!AMR-WB\n".toByteArray(Charsets.US_ASCII)

        fun concatenateAudioFiles(
            context: Context,
            inputFiles: Iterable<String>,
            outputFile: String,
            strategy: String = STRATEGY_NATIVE_LOSSLESS,
            onProgress: (Int) -> Unit = { },
        ): CompletableDeferred<Unit> {
            val inputs = inputFiles.toList()
            val completer = CompletableDeferred<Unit>()
            if (inputs.isEmpty()) {
                completer.completeExceptionally(ConcatenationException("No audio segments to merge"))
                return completer
            }

            if (strategy == STRATEGY_MEDIA3_TRANSFORMER) {
                runMedia3Transformer(
                    context = context,
                    inputFiles = inputs,
                    outputFile = outputFile,
                    onProgress = onProgress,
                    completer = completer,
                )
                return completer
            }

            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val outFile = File(outputFile)
                    outFile.parentFile?.mkdirs()
                    if (inputs.size == 1) {
                        copySingleInputToOutput(inputs.first(), outFile)
                        onProgress(1000)
                        completer.complete(Unit)
                        return@launch
                    }

                    val ext = outFile.extension.lowercase(Locale.ROOT)
                    when (ext) {
                        "aac" -> concatAacAdtsLossless(inputs, outFile, onProgress)
                        "amr" -> concatRawWithHeaderLossless(inputs, outFile, AMR_NB_HEADER, onProgress)
                        "awb" -> concatRawWithHeaderLossless(inputs, outFile, AMR_WB_HEADER, onProgress)
                        "mp4", "m4a", "3gp" -> concatWithMediaMuxerLossless(
                            inputs = inputs,
                            outputFile = outFile,
                            isVideo = false,
                            onProgress = onProgress,
                        )
                        else -> throw ConcatenationException(
                            "Lossless strategy does not support audio container .$ext"
                        )
                    }
                    completer.complete(Unit)
                } catch (e: Exception) {
                    Log.w(TAG, "Lossless audio concat failed ($strategy): ${e.message}")
                    completer.completeExceptionally(
                        e as? ConcatenationException
                            ?: ConcatenationException("Failed to concatenate audio: ${e.message}", e)
                    )
                }
            }
            return completer
        }

        fun concatenateVideoFiles(
            context: Context,
            inputFiles: Iterable<String>,
            outputFile: String,
            strategy: String = STRATEGY_NATIVE_LOSSLESS,
            onProgress: (Int) -> Unit = { },
        ): CompletableDeferred<Unit> {
            val inputs = inputFiles.toList()
            val completer = CompletableDeferred<Unit>()
            if (inputs.isEmpty()) {
                completer.completeExceptionally(ConcatenationException("No video segments to merge"))
                return completer
            }

            if (strategy == STRATEGY_MEDIA3_TRANSFORMER) {
                runMedia3Transformer(
                    context = context,
                    inputFiles = inputs,
                    outputFile = outputFile,
                    onProgress = onProgress,
                    completer = completer,
                )
                return completer
            }

            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val outFile = File(outputFile)
                    outFile.parentFile?.mkdirs()
                    if (inputs.size == 1 && !isFragmentedMp4(File(inputs.first()))) {
                        copySingleInputToOutput(inputs.first(), outFile)
                        onProgress(1000)
                        completer.complete(Unit)
                        return@launch
                    }

                    concatWithMediaMuxerLossless(
                        inputs = inputs,
                        outputFile = outFile,
                        isVideo = true,
                        onProgress = onProgress,
                    )
                    completer.complete(Unit)
                } catch (e: Exception) {
                    Log.w(TAG, "Lossless video concat failed ($strategy): ${e.message}")
                    completer.completeExceptionally(
                        e as? ConcatenationException
                            ?: ConcatenationException("Failed to concatenate video: ${e.message}", e)
                    )
                }
            }
            return completer
        }

        /**
         * 检测 MP4 文件顶层是否存在 moof box（Fragmented MP4）。
         * 单段 fMP4 导出时需经 MediaMuxer 重封装为带完整 moov/stts 索引的标准 MP4，避免播放器异常倍速或进度条失效。
         */
        internal fun isFragmentedMp4(file: File): Boolean {
            if (!file.exists() || file.length() < 8L) return false
            return try {
                FileInputStream(file).use { input ->
                    val header = ByteArray(8)
                    val extSize = ByteArray(8)
                    val fileLength = file.length()
                    var offset = 0L
                    while (offset + 8L <= fileLength) {
                        if (readFully(input, header) != 8) return false
                        val size32 = ((header[0].toLong() and 0xFFL) shl 24) or
                            ((header[1].toLong() and 0xFFL) shl 16) or
                            ((header[2].toLong() and 0xFFL) shl 8) or
                            (header[3].toLong() and 0xFFL)
                        val type = String(header, 4, 4, Charsets.US_ASCII)
                        if (type == "moof") {
                            return true
                        }
                        val boxSize: Long
                        val headerSize: Long
                        when (size32) {
                            1L -> {
                                if (readFully(input, extSize) != 8) return false
                                var s = 0L
                                for (i in 0 until 8) {
                                    s = (s shl 8) or (extSize[i].toLong() and 0xFFL)
                                }
                                boxSize = s
                                headerSize = 16L
                            }
                            0L -> {
                                boxSize = fileLength - offset
                                headerSize = 8L
                            }
                            else -> {
                                boxSize = size32
                                headerSize = 8L
                            }
                        }
                        if (boxSize < headerSize) return false
                        val payload = boxSize - headerSize
                        if (payload > fileLength - offset - headerSize) return false
                        skipFully(input, payload)
                        offset += boxSize
                    }
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun readFully(input: FileInputStream, buffer: ByteArray): Int {
            var total = 0
            while (total < buffer.size) {
                val n = input.read(buffer, total, buffer.size - total)
                if (n <= 0) break
                total += n
            }
            return total
        }

        private fun skipFully(input: FileInputStream, count: Long) {
            var remaining = count
            val scratch = ByteArray(8192)
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val toRead = remaining.coerceAtMost(scratch.size.toLong()).toInt()
                    val read = input.read(scratch, 0, toRead)
                    if (read <= 0) break
                    remaining -= read
                }
            }
        }

        private fun copySingleInputToOutput(inputPath: String, outFile: File) {
            val src = File(inputPath)
            if (!src.exists() || src.length() <= 0L) {
                throw ConcatenationException("Source segment missing or empty: $inputPath")
            }
            if (src.absolutePath == outFile.absolutePath) return
            src.inputStream().use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }

        /**
         * AAC ADTS 裸流纯字节无损拼接：自动定位帧同步头 0xFFF，跳过残损尾部字节。
         */
        private fun concatAacAdtsLossless(
            inputs: List<String>,
            outFile: File,
            onProgress: (Int) -> Unit,
        ) {
            var totalBytes = 0L
            for (path in inputs) {
                totalBytes += File(path).length().coerceAtLeast(1L)
            }
            var copiedBytes = 0L
            val buffer = ByteArray(64 * 1024)

            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { output ->
                for ((index, path) in inputs.withIndex()) {
                    val file = File(path)
                    if (!file.exists() || file.length() < 7L) continue

                    val data = file.readBytes()
                    val startOffset = findAdtsSyncOffset(data)
                    if (startOffset < 0) {
                        Log.w(TAG, "Skipping invalid ADTS segment ${file.name}")
                        continue
                    }

                    // 从 startOffset 开始按帧校验并写入完整 ADTS 帧
                    var pos = startOffset
                    while (pos + 7 <= data.size) {
                        if ((data[pos].toInt() and 0xFF) == 0xFF &&
                            (data[pos + 1].toInt() and 0xF0) == 0xF0
                        ) {
                            val frameLength = ((data[pos + 3].toInt() and 0x03) shl 11) or
                                ((data[pos + 4].toInt() and 0xFF) shl 3) or
                                ((data[pos + 5].toInt() and 0xE0) shr 5)
                            if (frameLength < 7 || pos + frameLength > data.size) {
                                break
                            }
                            output.write(data, pos, frameLength)
                            pos += frameLength
                        } else {
                            pos += 1
                        }
                    }

                    copiedBytes += file.length()
                    onProgress(((copiedBytes.toDouble() / totalBytes.toDouble()) * 1000.0).toInt())
                    Log.d(TAG, "ADTS appended segment ${index + 1}/${inputs.size}")
                }
                output.flush()
            }
            if (!outFile.exists() || outFile.length() == 0L) {
                throw ConcatenationException("ADTS merge produced empty output")
            }
            // 抑制未使用警告
            buffer.size
        }

        internal fun findAdtsSyncOffset(data: ByteArray): Int {
            var i = 0
            while (i + 7 <= data.size) {
                if ((data[i].toInt() and 0xFF) == 0xFF &&
                    (data[i + 1].toInt() and 0xF0) == 0xF0
                ) {
                    val frameLength = ((data[i + 3].toInt() and 0x03) shl 11) or
                        ((data[i + 4].toInt() and 0xFF) shl 3) or
                        ((data[i + 5].toInt() and 0xE0) shr 5)
                    if (frameLength >= 7 && i + frameLength <= data.size) {
                        return i
                    }
                }
                i += 1
            }
            return -1
        }

        private fun concatRawWithHeaderLossless(
            inputs: List<String>,
            outFile: File,
            header: ByteArray,
            onProgress: (Int) -> Unit,
        ) {
            var wroteHeader = false
            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { output ->
                for ((index, path) in inputs.withIndex()) {
                    val file = File(path)
                    if (!file.exists() || file.length() <= header.size) continue
                    BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
                        val headBuf = ByteArray(header.size)
                        val read = input.read(headBuf)
                        val matchesHeader = read == header.size && headBuf.contentEquals(header)
                        if (!wroteHeader) {
                            output.write(header)
                            wroteHeader = true
                            if (!matchesHeader && read > 0) {
                                output.write(headBuf, 0, read)
                            }
                        } else if (!matchesHeader && read > 0) {
                            output.write(headBuf, 0, read)
                        }
                        input.copyTo(output)
                    }
                    onProgress((((index + 1).toDouble() / inputs.size.toDouble()) * 1000.0).toInt())
                }
                output.flush()
            }
            if (!wroteHeader || outFile.length() <= header.size) {
                throw ConcatenationException("AMR merge produced empty output")
            }
        }

        /**
         * 原生 MediaExtractor + MediaMuxer 无损极速直拼。
         * 不做任何重编码，支持 MP4/3GP 视频（含可选音轨）与 M4A/MP4 纯音频。
         */
        private fun concatWithMediaMuxerLossless(
            inputs: List<String>,
            outputFile: File,
            isVideo: Boolean,
            onProgress: (Int) -> Unit,
        ) {
            val ext = outputFile.extension.lowercase(Locale.ROOT)
            val muxerFormat = when (ext) {
                "3gp" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP
                else -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }

            // 预探测第一段的有效轨道结构，确保后续各段轨道兼容
            val firstExtractor = MediaExtractor()
            var refVideoFormat: MediaFormat? = null
            var refAudioFormat: MediaFormat? = null
            var refVideoMime: String? = null
            var refAudioMime: String? = null
            var rotationDegrees = 0
            try {
                firstExtractor.setDataSource(inputs.first())
                for (i in 0 until firstExtractor.trackCount) {
                    val fmt = firstExtractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (isVideo && mime.startsWith("video/") && refVideoFormat == null) {
                        refVideoFormat = fmt
                        refVideoMime = mime
                        if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                            rotationDegrees = runCatching { fmt.getInteger(MediaFormat.KEY_ROTATION) }
                                .getOrDefault(0)
                        }
                    } else if (mime.startsWith("audio/") && refAudioFormat == null) {
                        refAudioFormat = fmt
                        refAudioMime = mime
                    }
                }
            } finally {
                runCatching { firstExtractor.release() }
            }

            if (isVideo && refVideoFormat == null) {
                throw ConcatenationException("First video segment has no video track")
            }
            if (!isVideo && refAudioFormat == null) {
                throw ConcatenationException("First audio segment has no audio track")
            }

            var muxer: MediaMuxer? = null
            var muxerStarted = false
            try {
                muxer = MediaMuxer(outputFile.absolutePath, muxerFormat)
                if (isVideo && rotationDegrees != 0) {
                    runCatching { muxer.setOrientationHint(rotationDegrees) }
                }

                val outVideoTrack = refVideoFormat?.let { muxer.addTrack(it) } ?: -1
                val outAudioTrack = refAudioFormat?.let { muxer.addTrack(it) } ?: -1
                muxer.start()
                muxerStarted = true

                var buffer = ByteBuffer.allocateDirect(DEFAULT_SAMPLE_BUFFER_SIZE)
                val bufferInfo = MediaCodec.BufferInfo()

                var globalOffsetUs = 0L
                var videoCursorUs = 0L
                var audioCursorUs = 0L
                var totalWrittenSamples = 0L

                for ((segIndex, path) in inputs.withIndex()) {
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(path)
                        var segVideoTrack = -1
                        var segAudioTrack = -1
                        var segDurationUs = 0L

                        for (i in 0 until extractor.trackCount) {
                            val fmt = extractor.getTrackFormat(i)
                            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                segDurationUs = maxOf(segDurationUs, fmt.getLong(MediaFormat.KEY_DURATION))
                            }
                            if (isVideo && mime.startsWith("video/") && segVideoTrack == -1) {
                                if (mime != refVideoMime || !isVideoFormatCompatible(refVideoFormat!!, fmt)) {
                                    throw ConcatenationException("Incompatible video format in segment ${File(path).name}")
                                }
                                segVideoTrack = i
                            } else if (mime.startsWith("audio/") && segAudioTrack == -1) {
                                if (refAudioFormat != null) {
                                    if (mime != refAudioMime || !isAudioFormatCompatible(refAudioFormat, fmt)) {
                                        throw ConcatenationException("Incompatible audio format in segment ${File(path).name}")
                                    }
                                    segAudioTrack = i
                                }
                            }
                        }

                        if (isVideo && segVideoTrack == -1) {
                            Log.w(TAG, "Skipping segment without video track: ${File(path).name}")
                            continue
                        }
                        if (outAudioTrack != -1 && segAudioTrack == -1) {
                            throw ConcatenationException("Segment missing expected audio track: ${File(path).name}")
                        }

                        if (segVideoTrack != -1) extractor.selectTrack(segVideoTrack)
                        if (segAudioTrack != -1) extractor.selectTrack(segAudioTrack)

                        val segStartOffsetUs = maxOf(globalOffsetUs, videoCursorUs, audioCursorUs)
                        var segVideoFirstPtsUs = -1L
                        var segAudioFirstPtsUs = -1L
                        var maxRawVideoPtsUs = -1L
                        var sawVideoKeyFrame = !isVideo
                        var wroteVideoInSeg = false
                        var wroteAudioInSeg = false
                        var lastVideoPtsInSegUs = segStartOffsetUs
                        var lastAudioPtsInSegUs = segStartOffsetUs

                        while (true) {
                            val trackIdx = extractor.sampleTrackIndex
                            if (trackIdx < 0) break

                            // 若遇到超大 4K 帧自动扩容 ByteBuffer，防止 BufferOverflow
                            val sampleSize = extractor.sampleSize
                            if (sampleSize > buffer.capacity()) {
                                val nextCap = (sampleSize * 2L).coerceAtMost(16L * 1024 * 1024).toInt()
                                buffer = ByteBuffer.allocateDirect(nextCap)
                            }
                            buffer.clear()

                            val readSize = extractor.readSampleData(buffer, 0)
                            if (readSize < 0) break

                            val rawPtsUs = extractor.sampleTime.coerceAtLeast(0L)
                            val flags = extractor.sampleFlags
                            val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0

                            val outTrack: Int
                            val adjustedPtsUs: Long
                            when (trackIdx) {
                                segVideoTrack -> {
                                    // 每段视频从首个关键帧开始写入，防止边界残留非关键帧引起花屏/绿屏
                                    if (!sawVideoKeyFrame) {
                                        if (isSync) {
                                            sawVideoKeyFrame = true
                                        } else {
                                            extractor.advance()
                                            continue
                                        }
                                    }
                                    if (maxRawVideoPtsUs >= 0L && rawPtsUs < maxRawVideoPtsUs) {
                                        // 检测到 B 帧乱序，抛异常交由 Media3 Transformer 重封装，避免强改 PTS 损坏帧序
                                        throw ConcatenationException(
                                            "Non-monotonic video PTS (B-frames) in ${File(path).name}; falling back to Media3 Transformer"
                                        )
                                    }
                                    maxRawVideoPtsUs = rawPtsUs
                                    if (segVideoFirstPtsUs < 0L) segVideoFirstPtsUs = rawPtsUs
                                    var candidatePts = segStartOffsetUs + (rawPtsUs - segVideoFirstPtsUs).coerceAtLeast(0L)
                                    if (wroteVideoInSeg && candidatePts <= lastVideoPtsInSegUs) {
                                        candidatePts = lastVideoPtsInSegUs + 1_000L
                                    }
                                    wroteVideoInSeg = true
                                    lastVideoPtsInSegUs = candidatePts
                                    adjustedPtsUs = candidatePts
                                    outTrack = outVideoTrack
                                }
                                segAudioTrack -> {
                                    if (isVideo && !sawVideoKeyFrame) {
                                        extractor.advance()
                                        continue
                                    }
                                    if (segAudioFirstPtsUs < 0L) segAudioFirstPtsUs = rawPtsUs
                                    var candidatePts = segStartOffsetUs + (rawPtsUs - segAudioFirstPtsUs).coerceAtLeast(0L)
                                    if (wroteAudioInSeg && candidatePts <= lastAudioPtsInSegUs) {
                                        candidatePts = lastAudioPtsInSegUs + 1_000L
                                    }
                                    wroteAudioInSeg = true
                                    lastAudioPtsInSegUs = candidatePts
                                    adjustedPtsUs = candidatePts
                                    outTrack = outAudioTrack
                                }
                                else -> {
                                    adjustedPtsUs = 0L
                                    outTrack = -1
                                }
                            }

                            if (outTrack >= 0) {
                                var codecFlags = 0
                                if (isSync) {
                                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                                }
                                if ((flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                                }
                                bufferInfo.set(0, readSize, adjustedPtsUs, codecFlags)
                                muxer.writeSampleData(outTrack, buffer, bufferInfo)
                                totalWrittenSamples += 1
                            }

                            extractor.advance()
                        }

                        // 计算下一段起点（预留约 1 帧间隔避免时间戳重叠）
                        val frameGapUs = 33_333L
                        videoCursorUs = maxOf(videoCursorUs, lastVideoPtsInSegUs + frameGapUs)
                        audioCursorUs = maxOf(audioCursorUs, lastAudioPtsInSegUs + 21_333L)
                        globalOffsetUs = maxOf(
                            globalOffsetUs + segDurationUs + 1_000L,
                            videoCursorUs,
                            audioCursorUs,
                        )

                        onProgress((((segIndex + 1).toDouble() / inputs.size.toDouble()) * 1000.0).toInt())
                    } finally {
                        runCatching { extractor.release() }
                    }
                }

                if (totalWrittenSamples == 0L) {
                    throw ConcatenationException("MediaMuxer wrote 0 samples")
                }
            } finally {
                if (muxer != null) {
                    if (muxerStarted) {
                        runCatching { muxer.stop() }
                    }
                    runCatching { muxer.release() }
                }
            }
        }

        private fun isVideoFormatCompatible(ref: MediaFormat, candidate: MediaFormat): Boolean {
            val rw = ref.getIntOrNull(MediaFormat.KEY_WIDTH)
            val rh = ref.getIntOrNull(MediaFormat.KEY_HEIGHT)
            val cw = candidate.getIntOrNull(MediaFormat.KEY_WIDTH)
            val ch = candidate.getIntOrNull(MediaFormat.KEY_HEIGHT)
            return rw == cw && rh == ch
        }

        private fun isAudioFormatCompatible(ref: MediaFormat, candidate: MediaFormat): Boolean {
            val rsr = ref.getIntOrNull(MediaFormat.KEY_SAMPLE_RATE)
            val rch = ref.getIntOrNull(MediaFormat.KEY_CHANNEL_COUNT)
            val csr = candidate.getIntOrNull(MediaFormat.KEY_SAMPLE_RATE)
            val cch = candidate.getIntOrNull(MediaFormat.KEY_CHANNEL_COUNT)
            return rsr == csr && rch == cch
        }

        private fun MediaFormat.getIntOrNull(key: String): Int? =
            if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

        /**
         * 使用 Jetpack Media3 Transformer 硬件加速转码拼接（当无损直拼因参数变化或容器不支持失败时启用）。
         */
        @OptIn(UnstableApi::class)
        private fun runMedia3Transformer(
            context: Context,
            inputFiles: List<String>,
            outputFile: String,
            onProgress: (Int) -> Unit,
            completer: CompletableDeferred<Unit>,
        ) {
            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                try {
                    val outFile = File(outputFile)
                    outFile.parentFile?.mkdirs()
                    if (outFile.exists()) {
                        outFile.delete()
                    }

                    val editedItems = inputFiles.map { path ->
                        val uri = if (path.startsWith("content://") || path.startsWith("file://")) {
                            Uri.parse(path)
                        } else {
                            Uri.fromFile(File(path))
                        }
                        EditedMediaItem.Builder(MediaItem.fromUri(uri)).build()
                    }

                    val sequence = EditedMediaItemSequence.Builder(
                        setOf(androidx.media3.common.C.TRACK_TYPE_AUDIO, androidx.media3.common.C.TRACK_TYPE_VIDEO),
                    ).apply {
                        editedItems.forEach { addItem(it) }
                    }.build()
                    val composition = Composition.Builder(sequence).build()
                    val progressHolder = ProgressHolder()
                    var finished = false

                    val transformer = Transformer.Builder(context.applicationContext)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                finished = true
                                onProgress(1000)
                                completer.complete(Unit)
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                finished = true
                                Log.e(TAG, "Media3 Transformer failed", exportException)
                                runCatching { outFile.delete() }
                                completer.completeExceptionally(
                                    ConcatenationException(
                                        "Media3 Transformer failed: ${exportException.errorCodeName}",
                                        exportException,
                                    )
                                )
                            }
                        })
                        .build()

                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (finished || completer.isCompleted) return
                            val state = transformer.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                onProgress(progressHolder.progress * 10)
                            }
                            mainHandler.postDelayed(this, PROGRESS_POLL_INTERVAL_MS)
                        }
                    }

                    transformer.start(composition, outFile.absolutePath)
                    mainHandler.postDelayed(pollRunnable, PROGRESS_POLL_INTERVAL_MS)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch Media3 Transformer", e)
                    completer.completeExceptionally(
                        ConcatenationException("Failed to start Media3 Transformer: ${e.message}", e)
                    )
                }
            }
        }
    }

    open class ConcatenationException(
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    // 兼容旧代码/测试引用别名
    class FFmpegException(
        message: String,
        cause: Throwable? = null,
    ) : ConcatenationException(message, cause)
}
