package dev.havenmab.automix

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.exp

/**
 * Beat This! (small0) + its log-mel front-end, both ONNX.
 * logmel.onnx : audio[1, N] @ 22050 Hz -> mel[frames, 128] @ 50 fps
 * beat_this_small0.onnx : mel[1, frames<=1500, 128] -> beat/downbeat logits[frames]
 */
class BeatModel(context: Context) : AutoCloseable {

    data class Result(val bpm: Double, val beats: FloatArray, val downbeats: FloatArray, val melFrames: Int)

    private val env = OrtEnvironment.getEnvironment()
    private val logmel: OrtSession
    private val beat: OrtSession

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        try {
            logmel = env.createSession(readAsset(context, "logmel.onnx"), opts)
            try {
                beat = env.createSession(readAsset(context, "beat_this_small0.onnx"), opts)
            } catch (failure: Throwable) {
                logmel.close()
                throw failure
            }
        } finally {
            opts.close()
        }
    }

    fun analyze(mono22k: FloatArray): Result {
        val mel = runLogmel(mono22k)
        val frames = mel.size / 128
        val (beatLogits, downLogits) = runBeat(mel, frames)
        val beatTimes = pickPeaks(beatLogits)
        val downTimes = pickPeaks(downLogits)
        val bpm = if (beatTimes.size >= 4) {
            val diffs = FloatArray(beatTimes.size - 1) { beatTimes[it + 1] - beatTimes[it] }
                .sorted()
            val median = diffs[diffs.size / 2]
            if (median > 1e-3f) 60.0 / median else 0.0
        } else 0.0
        return Result(bpm, beatTimes, downTimes, frames)
    }

    private fun runLogmel(mono: FloatArray): FloatArray {
        val chunk = 22050 * 30
        val outs = ArrayList<FloatArray>()
        var pos = 0
        while (pos < mono.size) {
            val n = minOf(chunk, mono.size - pos)
            val slice = FloatArray(n)
            System.arraycopy(mono, pos, slice, 0, n)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(slice), longArrayOf(1, n.toLong())).use { t ->
                logmel.run(mapOf("audio" to t)).use { r ->
                    val o = r[0].value
                    @Suppress("UNCHECKED_CAST")
                    val arr = o as Array<FloatArray>   // [frames,128]
                    val flat = FloatArray(arr.size * 128)
                    for (f in arr.indices) System.arraycopy(arr[f], 0, flat, f * 128, 128)
                    outs.add(flat)
                }
            }
            pos += n
        }
        var total = 0
        for (o in outs) total += o.size
        val mel = FloatArray(total)
        var off = 0
        for (o in outs) { System.arraycopy(o, 0, mel, off, o.size); off += o.size }
        return mel
    }

    private fun runBeat(mel: FloatArray, frames: Int): Pair<FloatArray, FloatArray> {
        val maxChunk = 1500
        val beatOut = FloatArray(frames)
        val downOut = FloatArray(frames)
        var start = 0
        while (start < frames) {
            val n = minOf(maxChunk, frames - start)
            val buf = FloatBuffer.allocate(n * 128)
            for (f in 0 until n) buf.put(mel, (start + f) * 128, 128)
            buf.rewind()
            val shape = longArrayOf(1, n.toLong(), 128)
            OnnxTensor.createTensor(env, buf, shape).use { t ->
                beat.run(mapOf("mel" to t)).use { r ->
                    val b = (r.get("beat_logits").get().value as Array<FloatArray>)[0]
                    val d = (r.get("downbeat_logits").get().value as Array<FloatArray>)[0]
                    for (i in 0 until n) {
                        if (start + i < frames) {
                            beatOut[start + i] = b[i]
                            downOut[start + i] = d[i]
                        }
                    }
                }
            }
            start += n
        }
        return beatOut to downOut
    }

    /** logits -> sigmoid -> local maxima; 50 fps here. */
    private fun pickPeaks(logits: FloatArray): FloatArray {
        val thr = 0.5f
        val minGap = 5   // 0.1 s
        val out = ArrayList<Float>()
        var last = -minGap
        for (i in logits.indices) {
            val p = 1f / (1f + exp(-logits[i]))
            if (p < thr) continue
            val prev = if (i > 0) 1f / (1f + exp(-logits[i - 1])) else 0f
            val next = if (i + 1 < logits.size) 1f / (1f + exp(-logits[i + 1])) else 0f
            if (p >= prev && p >= next && i - last >= minGap) {
                out.add(i / 50f)
                last = i
            }
        }
        return out.toFloatArray()
    }

    private fun readAsset(context: Context, name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }

    override fun close() {
        try {
            beat.close()
        } finally {
            logmel.close()
        }
    }
}
