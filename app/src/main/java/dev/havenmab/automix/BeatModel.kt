package dev.havenmab.automix

import android.content.Context
import android.os.Build
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp

/** Beat This! small0 和 log-mel 前端，模型在 22050 Hz 输入上输出每秒 50 帧。 */
class BeatModel internal constructor(readAsset: (String) -> ByteArray, nnapiCacheDir: File? = null) : AutoCloseable {
    constructor(context: Context) : this(
        { name -> context.assets.open(name).use { it.readBytes() } },
        // Android 10 起可以要求 NNAPI 只选用硬件驱动，避免把参考 CPU 实现计作加速。
        if (Build.VERSION.SDK_INT >= 29) context.cacheDir else null
    )

    data class Result(val bpm: Double, val beats: FloatArray, val downbeats: FloatArray, val melFrames: Int, val ep: String)

    private val env = OrtEnvironment.getEnvironment()
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val logmel = OrtModelSession(env, readAsset("logmel.onnx"), threads)
    private val beat: OrtModelSession

    init {
        try {
            beat = OrtModelSession(env, readAsset("beat_this_small0.onnx"), threads, nnapiCacheDir)
        } catch (failure: Throwable) {
            logmel.close()
            throw failure
        }
    }

    fun analyze(mono22k: FloatArray): Result {
        val mel = runLogmel(mono22k)
        val frames = mel.size / MEL_BINS
        val (beatLogits, downLogits) = runBeat(mel, frames)
        val beatTimes = pickPeaks(beatLogits)
        val downTimes = pickPeaks(downLogits)
        val bpm = if (beatTimes.size >= 4) {
            val diffs = FloatArray(beatTimes.size - 1) { beatTimes[it + 1] - beatTimes[it] }
                .sorted()
            val median = diffs[diffs.size / 2]
            if (median > 1e-3f) 60.0 / median else 0.0
        } else 0.0
        return Result(bpm, beatTimes, downTimes, frames, beat.ep)
    }

    private fun runLogmel(mono: FloatArray): FloatArray {
        val mel = FloatArray(logmelFrameCount(mono.size) * MEL_BINS)
        var pos = 0
        var offset = 0
        while (pos < mono.size) {
            val n = minOf(LOGMEL_CHUNK_SAMPLES, mono.size - pos)
            val input = FloatBuffer.wrap(mono, pos, n).slice()
            val count = logmelFrameCount(n) * MEL_BINS
            OnnxTensor.createTensor(env, input, longArrayOf(1, n.toLong())).use { t ->
                logmel.run(mapOf("audio" to t)).use { r ->
                    // 居中分帧会包含块末端的中心点。下一块包含同一时刻，只保留 [起点, 终点)。
                    (r[0] as OnnxTensor).floatBuffer.get(mel, offset, count)
                }
            }
            pos += n
            offset += count
        }
        return mel
    }

    private fun runBeat(mel: FloatArray, frames: Int): Pair<FloatArray, FloatArray> {
        val beatOut = FloatArray(frames)
        val downOut = FloatArray(frames)
        var start = 0
        while (start < frames) {
            val n = minOf(BEAT_CHUNK_FRAMES, frames - start)
            val buf = FloatBuffer.wrap(mel, start * MEL_BINS, n * MEL_BINS).slice()
            val shape = longArrayOf(1, n.toLong(), MEL_BINS.toLong())
            OnnxTensor.createTensor(env, buf, shape).use { t ->
                beat.run(mapOf("mel" to t)).use { r ->
                    (r.get("beat_logits").get() as OnnxTensor).floatBuffer.get(beatOut, start, n)
                    (r.get("downbeat_logits").get() as OnnxTensor).floatBuffer.get(downOut, start, n)
                }
            }
            start += n
        }
        return beatOut to downOut
    }

    /** 在 50 fps 的时间轴上选取通过 sigmoid 门限的局部峰。 */
    private fun pickPeaks(logits: FloatArray): FloatArray {
        val thr = 0.5f
        val minGap = 5
        val out = ArrayList<Float>()
        var last = -minGap
        for (i in logits.indices) {
            val p = 1f / (1f + exp(-logits[i]))
            if (p < thr) continue
            val prev = if (i > 0) 1f / (1f + exp(-logits[i - 1])) else 0f
            val next = if (i + 1 < logits.size) 1f / (1f + exp(-logits[i + 1])) else 0f
            if (p >= prev && p >= next && i - last >= minGap) {
                out.add(i / FPS.toFloat())
                last = i
            }
        }
        return out.toFloatArray()
    }

    override fun close() {
        try {
            beat.close()
        } finally {
            logmel.close()
        }
    }

    companion object {
        private const val FPS = 50
        private const val MEL_BINS = 128
        private const val LOGMEL_HOP = MixFeatures.SAMPLE_RATE / FPS
        private const val BEAT_CHUNK_FRAMES = 30 * FPS
        private const val LOGMEL_CHUNK_SAMPLES = BEAT_CHUNK_FRAMES * LOGMEL_HOP
        internal fun logmelFrameCount(samples: Int): Int = (samples + LOGMEL_HOP - 1) / LOGMEL_HOP
    }
}
