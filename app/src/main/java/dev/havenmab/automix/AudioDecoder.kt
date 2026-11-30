package dev.havenmab.automix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max

/**
 * Streaming decoder: MediaCodec -> interleaved float PCM, resampled on the fly.
 * Never boxes samples (no ArrayList<Float>), and pre-allocates from the track duration.
 */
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
        context.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
            extractor.setDataSource(pfd.fileDescriptor)
        }
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) { trackIndex = i; format = f; break }
        }
        require(trackIndex >= 0 && format != null) { "no audio track" }
        extractor.selectTrack(trackIndex)
        val originUs = extractor.sampleTime.coerceAtLeast(0L)
        val fromUs = originUs + startUs
        if (startUs > 0) extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val totalSec = durationSec(context, uri)
        val windowSec = if (windowUs == Long.MAX_VALUE) totalSec else windowUs / 1_000_000.0
        val expectFrames = (windowSec.coerceAtLeast(1.0) * targetRate * 1.15).toInt() + 1024
        var buf = FloatArray(expectFrames * targetChannels)
        var size = 0

        val step = srcRate.toDouble() / targetRate
        var srcPos = 0.0            // position in source frames since stream start
        var prevFrame = FloatArray(srcCh)
        var hasPrev = false

        fun push(outFrames: FloatArray, count: Int) {
            val need = (size + count * targetChannels)
            if (need > buf.size) {
                var n = buf.size
                while (n < need) n = max(n * 2, need)
                buf = buf.copyOf(n)
            }
            System.arraycopy(outFrames, 0, buf, size, count * targetChannels)
            size += count * targetChannels
        }

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        val stopUs = if (windowUs == Long.MAX_VALUE) Long.MAX_VALUE else fromUs + windowUs
        val scratch = FloatArray(4096 * targetChannels)
        var scratchCount = 0

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val ib: ByteBuffer = codec.getInputBuffer(inIdx)!!
                    val n = extractor.readSampleData(ib, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = extractor.sampleTime
                        if (stopUs != Long.MAX_VALUE && pts > stopUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, pts, 0)
                            extractor.advance()
                        }
                    }
                }
            }
            when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER, MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                else -> if (outIdx >= 0) {
                    val ob = codec.getOutputBuffer(outIdx)!!
                    ob.order(ByteOrder.LITTLE_ENDIAN)
                    ob.limit(info.offset + info.size)
                    ob.position(info.offset)
                    val shorts = ob.asShortBuffer()
                    val frames = info.size / 2 / srcCh
                    // seekTo 会落在前一个同步点，按解码时间戳裁到目标采样位置。
                    val pts = info.presentationTimeUs
                    val first = if (startUs == 0L) 0 else
                        ceil((fromUs - pts) * (srcRate / 1_000_000.0)).toInt().coerceIn(0, frames)
                    val last = if (stopUs == Long.MAX_VALUE) frames else
                        ceil((stopUs - pts) * (srcRate / 1_000_000.0)).toInt().coerceIn(0, frames)
                    shorts.position(first * srcCh)
                    scratchCount = 0
                    for (f in first until last) {
                        val cur = FloatArray(srcCh)
                        for (c in 0 until srcCh) cur[c] = shorts.get() / 32768f
                        if (!hasPrev) { prevFrame = cur; hasPrev = true; srcPos = 0.0 }
                        // emit every output frame whose source position is inside [prevFrame, cur]
                        while (srcPos <= 1.0) {
                            for (c in 0 until targetChannels) {
                                val sc = if (c < srcCh) c else 0
                                val v = prevFrame[sc] + (cur[sc] - prevFrame[sc]) * srcPos.toFloat()
                                scratch[scratchCount * targetChannels + c] = v
                            }
                            scratchCount++
                            if (scratchCount * targetChannels >= scratch.size - targetChannels) {
                                push(scratch, scratchCount); scratchCount = 0
                            }
                            srcPos += step
                        }
                        srcPos -= 1.0
                        prevFrame = cur
                    }
                    if (scratchCount > 0) { push(scratch, scratchCount); scratchCount = 0 }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (stopUs != Long.MAX_VALUE && info.presentationTimeUs > stopUs) outputDone = true
                }
            }
        }
        codec.stop(); codec.release(); extractor.release()

        val out = buf.copyOf(size)
        return Pcm(out, targetRate, targetChannels)
    }

    fun mono(context: Context, uri: Uri): FloatArray =
        decode(context, uri, 22050, 1).samples
}
