package dev.havenmab.automix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Decodes a media file to interleaved float PCM at a requested rate/channel count.
 * Only used on short windows (tail of A, head of B) or mono analysis passes.
 */
object AudioDecoder {

    data class Pcm(val samples: FloatArray, val sampleRate: Int, val channels: Int) {
        val frames: Int get() = samples.size / channels
        fun seconds(): Double = frames.toDouble() / sampleRate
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
        if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val out = ArrayList<Float>(1 shl 20)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        val stopUs = if (windowUs == Long.MAX_VALUE) Long.MAX_VALUE else startUs + windowUs

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf: ByteBuffer = codec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = extractor.sampleTime
                        if (stopUs != Long.MAX_VALUE && pts > stopUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, pts, 0)
                            extractor.advance()
                        }
                    }
                }
            }
            when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                else -> if (outIdx >= 0) {
                    val buf = codec.getOutputBuffer(outIdx)!!
                    buf.order(ByteOrder.LITTLE_ENDIAN)
                    val shorts = buf.asShortBuffer()
                    val n = info.size / 2
                    for (i in 0 until n) out.add(shorts.get(i) / 32768f)
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (stopUs != Long.MAX_VALUE && info.presentationTimeUs > stopUs) outputDone = true
                }
            }
        }
        codec.stop(); codec.release(); extractor.release()

        val src = out.toFloatArray()
        val resampled = if (targetChannels == srcChannels && targetRate == srcRate) src
                        else convert(src, srcRate, srcChannels, targetRate, targetChannels)
        return Pcm(resampled, targetRate, targetChannels)
    }

    private fun convert(input: FloatArray, srcRate: Int, srcCh: Int, dstRate: Int, dstCh: Int): FloatArray {
        val srcFrames = input.size / srcCh
        val dstFrames = if (srcRate == dstRate) srcFrames else (srcFrames.toDouble() * dstRate / srcRate).toInt()
        val out = FloatArray(dstFrames * dstCh)
        val ratio = srcRate.toDouble() / dstRate
        for (i in 0 until dstFrames) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, srcFrames - 1)
            val i1 = min(i0 + 1, srcFrames - 1)
            val frac = (pos - i0).toFloat()
            for (c in 0 until dstCh) {
                val sc = if (c < srcCh) c else 0
                val a = input[i0 * srcCh + sc]
                val b = input[i1 * srcCh + sc]
                out[i * dstCh + c] = a + (b - a) * frac
            }
        }
        return out
    }

    fun mono(pcm: Pcm): FloatArray {
        if (pcm.channels == 1) return pcm.samples
        val frames = pcm.frames
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var v = 0f
            for (c in 0 until pcm.channels) v += pcm.samples[i * pcm.channels + c]
            out[i] = v / pcm.channels
        }
        return out
    }

    fun peak(pcm: Pcm): Float {
        var p = 0f
        for (s in pcm.samples) p = max(p, abs(s))
        return p
    }
}
