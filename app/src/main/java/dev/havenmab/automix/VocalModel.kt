package dev.havenmab.automix

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 用 MDX 的人声复谱直接评分。活动中的分析任务共用一个 session。 */
internal class VocalModel private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val outputName: String
) : AutoCloseable {
    data class Chunk(val startSec: Double, val endSec: Double, val score: Double)
    data class Result(val chunks: List<Chunk>, val inferenceMs: Long)

    private val stft = VocalStft()
    private val input = tensorBuffer()
    private val output = tensorBuffer()

    fun analyze(
        pcm: AudioDecoder.Pcm,
        startSec: Double = 0.0,
        isCurrent: () -> Boolean = { true }
    ): Result? {
        if (pcm.sampleRate != SAMPLE_RATE || pcm.channels != 2 || pcm.frames == 0) return null
        val windowFrames = minOf(pcm.frames, SAMPLE_RATE * WINDOW_SECONDS)
        val chunks = ArrayList<Chunk>()
        var inferenceNs = 0L
        try {
            OnnxTensor.createTensor(env, input, SHAPE).use { inputTensor ->
                OnnxTensor.createTensor(env, output, SHAPE).use { outputTensor ->
                    val inputs = mapOf(inputName to inputTensor)
                    val outputs = mapOf(outputName to outputTensor)
                    for (start in 0 until windowFrames step SAMPLE_RATE * CHUNK_SECONDS) {
                        if (!isCurrent()) return null
                        val frames = minOf(SAMPLE_RATE * CHUNK_SECONDS, windowFrames - start)
                        val score = if (hasSignal(pcm.samples, start, frames)) {
                            val inputEnergy = stft.fill(pcm.samples, start, frames, input)
                            if (!isCurrent()) return null
                            val t0 = System.nanoTime()
                            session.run(inputs, outputs).use { inferenceNs += System.nanoTime() - t0 }
                            val energy = stft.vocalEnergy(output, frames)
                            if (!energy.isFinite()) continue
                            normalize(energy, inputEnergy)
                        } else 0.0
                        chunks.add(Chunk(
                            startSec + start.toDouble() / SAMPLE_RATE,
                            startSec + (start + frames).toDouble() / SAMPLE_RATE,
                            score
                        ))
                    }
                }
            }
        } catch (_: OrtException) {
            // 已完成的分块仍可用于评分，剩余窗口由 HPSS 补齐。
        }
        return if (isCurrent() && chunks.isNotEmpty()) Result(chunks, inferenceNs / 1_000_000) else null
    }

    override fun close() = session.close()

    companion object {
        const val ASSET_NAME = "vocal_mdx.onnx"
        const val SAMPLE_RATE = 44100
        const val WINDOW_SECONDS = 12
        private const val CHUNK_SECONDS = 6
        private const val REFERENCE_ENERGY_RATIO = 0.20
        @Volatile
        var epName: String = "cpu"
            private set
        private val SHAPE = longArrayOf(1, 4, VocalStft.BINS.toLong(), VocalStft.FRAMES.toLong())

        fun open(readAsset: () -> InputStream): VocalModel? = try {
            val bytes = readAsset().use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            // 多线程 + 尝试 NNAPI（真机 NPU 路径），失败自动回退 CPU。
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            fun build(nnapi: Boolean): OrtSession = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(threads)
                options.setInterOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                if (nnapi) {
                    try { options.addNnapi() } catch (_: Throwable) { }
                }
                env.createSession(bytes, options)
            }
            val session = try {
                build(true).also { epName = "nnapi" }
            } catch (t: Throwable) {
                epName = "cpu"
                build(false)
            }
            val input = session.inputInfo.values.singleOrNull()
            val output = session.outputInfo.values.singleOrNull()
            if (input != null && output != null && matchesShape(input.info) && matchesShape(output.info)) {
                VocalModel(env, session, input.name, output.name)
            } else {
                session.close()
                null
            }
        } catch (_: IOException) {
            null
        } catch (_: OrtException) {
            null
        } catch (_: LinkageError) {
            null
        }

        private fun matchesShape(info: Any): Boolean {
            if (info !is TensorInfo || info.type != OnnxJavaType.FLOAT) return false
            val shape = info.shape
            return shape.size == SHAPE.size && (shape[0] == 1L || shape[0] < 0L) &&
                (1 until shape.size).all { shape[it] == SHAPE[it] }
        }

        private fun tensorBuffer(): FloatBuffer =
            ByteBuffer.allocateDirect(Float.SIZE_BYTES * 4 * VocalStft.BINS * VocalStft.FRAMES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()

        private fun hasSignal(samples: FloatArray, start: Int, frames: Int): Boolean {
            var energy = 0.0
            for (i in 2 * start until 2 * (start + frames)) energy += samples[i].toDouble() * samples[i]
            // 跳过低于 -60 dBFS 的块，避免静音预测的量化底噪主导能量比。
            return energy > 2 * frames * 1e-6
        }

        private fun normalize(vocalEnergy: Double, inputEnergy: Double): Double =
            if (inputEnergy > 0.0) sqrt(vocalEnergy / inputEnergy / REFERENCE_ENERGY_RATIO).coerceIn(0.0, 1.0) else 0.0
    }
}

internal class VocalStft {
    private val real = Array(3) { DoubleArray(BINS) }
    private val imaginary = Array(3) { DoubleArray(BINS) }

    fun fill(samples: FloatArray, startFrame: Int, frames: Int, buffer: FloatBuffer): Double {
        val validFrames = validFrames(frames)
        val span = (FRAMES - 1) * HOP
        val firstCenter = ((frames - span) / 2).coerceAtLeast(0)
        val padded = maxOf(frames, span + 1)
        var energy = 0.0
        for (channel in 0..1) {
            val realBase = 2 * channel * PLANE
            val imaginaryBase = realBase + PLANE
            for (time in 0 until FRAMES) {
                val start = firstCenter + time * HOP - FFT_SIZE / 2
                for (part in 0..2) {
                    val re = real[part]
                    val im = imaginary[part]
                    im.fill(0.0)
                    for (i in 0 until BINS) {
                        val point = 3 * i + part
                        val local = start + point
                        // 居中周期 Hann，块边缘镜像，短块右侧先补零到模型帧数。
                        val reflected = when {
                            local < 0 -> -local
                            local >= padded -> 2 * (padded - 1) - local
                            else -> local
                        }
                        val sample = if (reflected < frames) samples[2 * (startFrame + reflected) + channel] else 0f
                        re[fft.reversedIndex(i)] = sample * window[point]
                    }
                    fft.transformBitReversed(re, im)
                }
                // 6144 = 3 × 2048，合并三路交错的 FFT，保留模型频点的精确频率。
                for (bin in 0 until BINS) {
                    val re = real[0][bin] + real[1][bin] * cos1[bin] - imaginary[1][bin] * sin1[bin] +
                        real[2][bin] * cos2[bin] - imaginary[2][bin] * sin2[bin]
                    val im = imaginary[0][bin] + real[1][bin] * sin1[bin] + imaginary[1][bin] * cos1[bin] +
                        real[2][bin] * sin2[bin] + imaginary[2][bin] * cos2[bin]
                    val index = bin * FRAMES + time
                    buffer.put(realBase + index, re.toFloat())
                    buffer.put(imaginaryBase + index, im.toFloat())
                    if (time < validFrames) energy += re * re + im * im
                }
            }
        }
        return energy
    }

    fun vocalEnergy(buffer: FloatBuffer, frames: Int): Double {
        var energy = 0.0
        val validFrames = validFrames(frames)
        for (component in 0 until 4) {
            for (bin in FIRST_VOCAL_BIN..LAST_VOCAL_BIN) {
                val start = component * PLANE + bin * FRAMES
                for (i in start until start + validFrames) {
                    val value = buffer.get(i).toDouble()
                    energy += value * value
                }
            }
        }
        return energy
    }

    private fun validFrames(samples: Int): Int = minOf(FRAMES, (samples + HOP - 1) / HOP)

    companion object {
        const val FFT_SIZE = 6144
        const val BINS = 2048
        const val FRAMES = 256
        const val HOP = 1024
        private const val PLANE = BINS * FRAMES
        private const val FIRST_VOCAL_BIN = (200 * FFT_SIZE + VocalModel.SAMPLE_RATE - 1) / VocalModel.SAMPLE_RATE
        private const val LAST_VOCAL_BIN = 4000 * FFT_SIZE / VocalModel.SAMPLE_RATE
        private val fft = Radix2Fft(BINS)
        private val window = DoubleArray(FFT_SIZE) { 0.5 - 0.5 * cos(2 * PI * it / FFT_SIZE) }
        private val cos1 = DoubleArray(BINS) { cos(-2 * PI * it / FFT_SIZE) }
        private val sin1 = DoubleArray(BINS) { sin(-2 * PI * it / FFT_SIZE) }
        private val cos2 = DoubleArray(BINS) { cos(-4 * PI * it / FFT_SIZE) }
        private val sin2 = DoubleArray(BINS) { sin(-4 * PI * it / FFT_SIZE) }
    }
}
