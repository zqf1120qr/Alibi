package app.myzel394.alibi.services

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 零间隙（Zero-gap）音频分片录制引擎。
 * 基于单实例 AudioRecord 持续采集 PCM 流 + MediaCodec AAC-LC 硬件/系统编码，
 * 输出带 ADTS 帧头的 .aac 切片；切分片仅做输出文件句柄原子切换，不中断麦克风采集，实现 0ms 接缝丢声。
 * 同时内置可选静音跳过（VAD）：基于 RMS 分贝阈值自动跳过长时间无声空白并保留字头/字尾缓冲。
 */
class ZeroGapAudioEngine(
    private val sampleRate: Int = 48_000,
    private val bitRate: Int = 128_000,
    private val vadEnabled: Boolean = false,
    private val vadThresholdDb: Int = -42,
    private val onError: (Throwable) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private val maxAmplitudeRef = AtomicInteger(0)
    private val outputLock = Any()
    private val skippedSilenceMs = AtomicLong(0L)

    private var audioRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var workerThread: Thread? = null
    private var currentOutputStream: BufferedOutputStream? = null
    private var currentOutputFile: File? = null

    val maxAmplitude: Int
        get() = maxAmplitudeRef.getAndSet(0)

    val totalSkippedSilenceMs: Long
        get() = skippedSilenceMs.get()

    @SuppressLint("MissingPermission")
    fun start(initialOutputFile: File): Boolean {
        if (running.get()) return true

        val resolvedSampleRate = sampleRate.coerceIn(16_000, 96_000)
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(
            resolvedSampleRate,
            channelConfig,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Unsupported AudioRecord configuration sampleRate=$resolvedSampleRate")
            return false
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                resolvedSampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 4).coerceAtLeast(8192),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioRecord", e)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        val encoder = try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                resolvedSampleRate,
                1,
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate.coerceIn(32_000, 320_000))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AAC MediaCodec", e)
            record.release()
            return false
        }

        audioRecord = record
        codec = encoder
        skippedSilenceMs.set(0L)
        switchOutputFile(initialOutputFile)

        running.set(true)
        record.startRecording()

        val freqIndex = sampleRateToAdtsIndex(resolvedSampleRate)
        workerThread = Thread({
            runCaptureAndEncodeLoop(record, encoder, resolvedSampleRate, freqIndex)
        }, "AlibiZeroGapAudio").apply { start() }

        return true
    }

    /**
     * 无缝原子切换下一个分片输出文件，麦克风采集与编码器完全不中断。
     */
    fun switchOutputFile(nextFile: File) {
        synchronized(outputLock) {
            runCatching { currentOutputStream?.flush() }
            runCatching { currentOutputStream?.close() }
            nextFile.parentFile?.mkdirs()
            currentOutputFile = nextFile
            currentOutputStream = BufferedOutputStream(FileOutputStream(nextFile), 32 * 1024)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { workerThread?.join(1500L) }
        workerThread = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        synchronized(outputLock) {
            runCatching { currentOutputStream?.flush() }
            runCatching { currentOutputStream?.close() }
            currentOutputStream = null
            currentOutputFile = null
        }
    }

    private fun runCaptureAndEncodeLoop(
        record: AudioRecord,
        encoder: MediaCodec,
        actualSampleRate: Int,
        adtsFreqIndex: Int,
    ) {
        val pcmChunkSize = 2048 // 1024 samples of PCM-16 (~21ms @ 48kHz)
        val pcmBuffer = ByteArray(pcmChunkSize)
        val bufferInfo = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()

        // VAD 状态：触发静音前保留 1200ms 尾音，避免吞字头字尾
        var lastVoiceTimeMs = System.currentTimeMillis()
        val hangOverMs = 1_200L

        try {
            while (running.get()) {
                val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                if (read <= 0) continue

                val peak = computePeakAmplitude(pcmBuffer, read)
                val prev = maxAmplitudeRef.get()
                if (peak > prev) {
                    maxAmplitudeRef.set(peak)
                }

                if (vadEnabled) {
                    val db = computeRmsDb(pcmBuffer, read)
                    val nowMs = System.currentTimeMillis()
                    if (db >= vadThresholdDb) {
                        lastVoiceTimeMs = nowMs
                    } else if (nowMs - lastVoiceTimeMs > hangOverMs) {
                        val samples = read / 2
                        val chunkDurationMs = (samples * 1000L) / actualSampleRate.coerceAtLeast(1)
                        skippedSilenceMs.addAndGet(chunkDurationMs)
                        continue
                    }
                }

                val inIdx = encoder.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = read.coerceAtMost(inBuf.remaining())
                        inBuf.put(pcmBuffer, 0, copyLen)
                        val ptsUs = ((System.nanoTime() - startNs) / 1000L).coerceAtLeast(0L)
                        encoder.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                    }
                }

                drainEncodedAac(encoder, bufferInfo, adtsFreqIndex, channelCount = 1)
            }

            // Flush remaining samples
            val eosIdx = encoder.dequeueInputBuffer(50_000L)
            if (eosIdx >= 0) {
                val ptsUs = ((System.nanoTime() - startNs) / 1000L).coerceAtLeast(0L)
                encoder.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            repeat(10) {
                drainEncodedAac(encoder, bufferInfo, adtsFreqIndex, channelCount = 1)
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Zero-gap audio loop error", e)
                onError(e)
            }
        }
    }

    private fun drainEncodedAac(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        adtsFreqIndex: Int,
        channelCount: Int,
    ) {
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIdx < 0) break
            val outBuf = encoder.getOutputBuffer(outIdx)
            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (outBuf != null && bufferInfo.size > 0 && !isConfig) {
                val packetSize = bufferInfo.size + 7
                val adtsPacket = ByteArray(packetSize)
                writeAdtsHeader(adtsPacket, packetSize, adtsFreqIndex, channelCount)
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                outBuf.get(adtsPacket, 7, bufferInfo.size)

                synchronized(outputLock) {
                    runCatching { currentOutputStream?.write(adtsPacket) }
                }
            }
            encoder.releaseOutputBuffer(outIdx, false)
        }
    }

    companion object {
        private const val TAG = "ZeroGapAudioEngine"

        fun computePeakAmplitude(pcm16Le: ByteArray, length: Int): Int {
            var peak = 0
            var i = 0
            while (i + 1 < length) {
                val sample = ((pcm16Le[i + 1].toInt() shl 8) or (pcm16Le[i].toInt() and 0xFF)).toShort()
                val magnitude = abs(sample.toInt())
                if (magnitude > peak) peak = magnitude
                i += 2
            }
            return peak
        }

        fun computeRmsDb(pcm16Le: ByteArray, length: Int): Double {
            if (length < 2) return -96.0
            var sumSq = 0.0
            var count = 0
            var i = 0
            while (i + 1 < length) {
                val sample = ((pcm16Le[i + 1].toInt() shl 8) or (pcm16Le[i].toInt() and 0xFF)).toShort()
                val normalized = sample / 32768.0
                sumSq += normalized * normalized
                count += 1
                i += 2
            }
            if (count == 0) return -96.0
            val rms = sqrt(sumSq / count)
            return if (rms <= 1e-6) -96.0 else 20.0 * log10(rms)
        }

        fun sampleRateToAdtsIndex(sampleRate: Int): Int = when (sampleRate) {
            96_000 -> 0
            88_200 -> 1
            64_000 -> 2
            48_000 -> 3
            44_100 -> 4
            32_000 -> 5
            24_000 -> 6
            22_050 -> 7
            16_000 -> 8
            12_000 -> 9
            11_025 -> 10
            8_000 -> 11
            else -> 3
        }

        fun writeAdtsHeader(
            packet: ByteArray,
            packetLen: Int,
            freqIdx: Int,
            chanCfg: Int,
        ) {
            val profile = 2 // AAC LC
            packet[0] = 0xFF.toByte()
            packet[1] = 0xF9.toByte()
            packet[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (chanCfg shr 2)).toByte()
            packet[3] = (((chanCfg and 3) shl 6) + (packetLen shr 11)).toByte()
            packet[4] = ((packetLen and 0x7FF) shr 3).toByte()
            packet[5] = (((packetLen and 7) shl 5) + 0x1F).toByte()
            packet[6] = 0xFC.toByte()
        }
    }
}
