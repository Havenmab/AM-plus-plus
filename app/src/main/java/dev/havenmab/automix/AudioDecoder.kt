package dev.havenmab.automix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.ceil

/** 流式解码为交错的浮点 PCM，并按需重采样。 */
object AudioDecoder {

    data class Pcm(val samples: FloatArray, val sampleRate: Int, val channels: Int) {
        val frames: Int get() = samples.size / channels
        fun seconds(): Double = frames.toDouble() / sampleRate
    }

    fun durationSec(context: Context, uri: Uri): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
        } catch (t: Throwable) {
            0.0
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    fun decode(
        context: Context,
        uri: Uri,
        targetRate: Int,
        targetChannels: Int,
        startUs: Long = 0L,
        windowUs: Long = Long.MAX_VALUE
    ): Pcm {
        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
            }
            var format: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(index)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    extractor.selectTrack(index)
                    format = candidate
                    break
                }
            }
            requireNotNull(format) { "没有音频轨道" }
            val sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val sourceChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val fromUs = extractor.sampleTime.coerceAtLeast(0L) + startUs
            val stopUs = if (windowUs == Long.MAX_VALUE) Long.MAX_VALUE else fromUs + windowUs
            if (startUs > 0) extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val windowSec = when {
                windowUs != Long.MAX_VALUE -> windowUs / 1_000_000.0
                format.containsKey(MediaFormat.KEY_DURATION) ->
                    (format.getLong(MediaFormat.KEY_DURATION) - startUs) / 1_000_000.0
                else -> durationSec(context, uri) - startUs / 1_000_000.0
            }
            val expectedFrames = (windowSec.coerceAtLeast(1.0) * targetRate).toInt() + 1024
            val resampler = Pcm16Resampler(sourceRate, sourceChannels, targetRate, targetChannels, expectedFrames)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                decodeBuffers(codec, extractor, sourceRate, sourceChannels, fromUs, stopUs, startUs > 0, resampler)
            } finally {
                codec.release()
            }
            return Pcm(resampler.finish(), targetRate, targetChannels)
        } finally {
            extractor.release()
        }
    }

    private fun decodeBuffers(
        codec: MediaCodec, extractor: MediaExtractor, sourceRate: Int, sourceChannels: Int,
        fromUs: Long, stopUs: Long, seeked: Boolean, resampler: Pcm16Resampler
    ) {
        val info = MediaCodec.BufferInfo()
        val sourceFramesPerUs = sourceRate / 1_000_000.0
        val bytesPerFrame = 2 * sourceChannels
        var inputDone = false
        while (true) {
            var queuedInput = false
            // 先填满当前可用的输入缓冲，只有没有新输入可送时才等待输出。
            while (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(0)
                if (inputIndex < 0) break
                val pts = extractor.sampleTime
                val size = if (pts < 0L || pts > stopUs) -1 else
                    extractor.readSampleData(codec.getInputBuffer(inputIndex)!!, 0)
                if (size < 0) {
                    codec.queueInputBuffer(inputIndex, 0, 0, pts.coerceAtLeast(0L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(inputIndex, 0, size, pts, 0)
                    extractor.advance()
                }
                queuedInput = true
            }
            val outputIndex = codec.dequeueOutputBuffer(info, if (queuedInput && !inputDone) 0L else 10_000L)
            if (outputIndex < 0) continue

            val pts = info.presentationTimeUs
            val frames = info.size / bytesPerFrame
            if (frames > 0) {
                // seekTo 会落在前一个同步点，按输出时间戳裁到目标采样位置。
                val first = if (seeked) ceil((fromUs - pts) * sourceFramesPerUs).toInt().coerceIn(0, frames) else 0
                val last = if (stopUs == Long.MAX_VALUE) frames else
                    ceil((stopUs - pts) * sourceFramesPerUs).toInt().coerceIn(0, frames)
                if (first < last) {
                    val buffer = codec.getOutputBuffer(outputIndex)!!.order(ByteOrder.LITTLE_ENDIAN)
                    buffer.limit(info.offset + last * bytesPerFrame)
                    buffer.position(info.offset + first * bytesPerFrame)
                    resampler.append(buffer.asShortBuffer(), last - first)
                }
            }
            codec.releaseOutputBuffer(outputIndex, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || pts > stopUs) return
        }
    }

    fun mono(context: Context, uri: Uri): FloatArray =
        decode(context, uri, 22050, 1).samples
}
