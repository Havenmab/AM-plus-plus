package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

object MixFeatures {
    const val SAMPLE_RATE = 22050
    private const val FRAME = 4096
    private const val HOP = 1024

    data class Frame(
        val timeSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalRatio: Double,
        val bassRatio: Double
    )

    data class Bar(
        val startSec: Double,
        val endSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalRatio: Double,
        val bassRatio: Double,
        val hasVocals: Boolean
    )

    data class Key(val root: Int, val isMajor: Boolean) {
        init {
            require(root in 0..11)
        }
    }

    data class Analysis(val frames: List<Frame>, val key: Key?)

    data class RmsWindow(val startSec: Double, val endSec: Double, val rms: Double)

    fun rmsWindows(mono: FloatArray): List<RmsWindow> = buildList {
        // 短窗能分辨小节内部的静音，也便于比较两首歌在同一输出时刻的电平。
        val block = SAMPLE_RATE / 20
        for (start in mono.indices step block) {
            val end = minOf(start + block, mono.size)
            var squares = 0.0
            for (i in start until end) squares += mono[i].toDouble() * mono[i]
            add(RmsWindow(start.toDouble() / SAMPLE_RATE, end.toDouble() / SAMPLE_RATE, sqrt(squares / (end - start))))
        }
    }

    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2.0 * PI * it / FRAME) }
    private val fft = Radix2Fft(FRAME)
    private val majorProfile = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minorProfile = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun firstAudibleSec(mono: FloatArray): Double {
        // 用 10 毫秒的 PCM 窗找片头有效音频。阈值固定在 -60 dBFS，保留安静的前奏。
        val block = SAMPLE_RATE / 100
        for (start in mono.indices step block) {
            val end = minOf(start + block, mono.size)
            var squares = 0.0
            for (i in start until end) squares += mono[i].toDouble() * mono[i]
            if (squares >= (end - start) * 1e-6) {
                val time = start.toDouble() / SAMPLE_RATE
                return if (time < 0.05) 0.0 else time
            }
        }
        return 0.0
    }

    fun analyze(mono: FloatArray): Analysis {
        val frames = ArrayList<Frame>()
        val real = DoubleArray(FRAME)
        val imaginary = DoubleArray(FRAME)
        val power = DoubleArray(FRAME / 2 + 1)
        val previous = DoubleArray(power.size)
        val chroma = DoubleArray(12)
        val frameChroma = DoubleArray(12)
        var offset = 0
        while (offset < mono.size) {
            val count = minOf(FRAME, mono.size - offset)
            var squares = 0.0
            imaginary.fill(0.0)
            // 写入位逆序数组，供迭代 FFT 原地计算。
            for (i in 0 until FRAME) {
                val sample = if (i < count) mono[offset + i].toDouble() else 0.0
                squares += sample * sample
                real[fft.reversedIndex(i)] = sample * window[i]
            }
            fft.transformBitReversed(real, imaginary)
            var flux = 0.0
            var total = 0.0
            var peak = 0.0
            var vocal = 0.0
            var bass = 0.0
            for (bin in 1 until power.size) {
                val energy = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                val magnitude = sqrt(energy) / FRAME
                val hz = bin.toDouble() * SAMPLE_RATE / FRAME
                power[bin] = energy
                flux += (magnitude - previous[bin]).coerceAtLeast(0.0)
                previous[bin] = magnitude
                total += energy
                peak = maxOf(peak, energy)
                if (hz in 300.0..4000.0) vocal += energy
                if (hz < 200.0) bass += energy
            }
            val rms = sqrt(squares / count)
            if (rms >= 0.002) accumulateChroma(power, total, peak, frameChroma, chroma)
            frames.add(
                Frame(
                    (offset + count / 2.0) / SAMPLE_RATE,
                    rms,
                    flux,
                    if (total > 0.0) vocal / total else 0.0,
                    if (total > 0.0) bass / total else 0.0
                )
            )
            if (count < FRAME) break
            offset += HOP
        }
        return Analysis(frames, estimateKey(chroma))
    }

    fun aggregateBars(
        frames: List<Frame>,
        beats: FloatArray,
        downbeats: FloatArray,
        durationSec: Double
    ): List<Bar> {
        if (durationSec <= 0.0 || !durationSec.isFinite()) return emptyList()
        val boundaries = (listOf(0.0) + barStarts(beats, downbeats, durationSec) + durationSec).distinct()
        val levels = frames.map { it.rms }.sorted()
        val reference = if (levels.isEmpty()) 0.0 else levels[(levels.lastIndex * 0.85).toInt()]
        val vocalFloor = maxOf(0.002, reference * 0.12)
        var frameIndex = 0
        return boundaries.zipWithNext { start, end ->
            var squares = 0.0
            var flux = 0.0
            var vocal = 0.0
            var bass = 0.0
            var voiced = 0
            val first = frameIndex
            while (frameIndex < frames.size && frames[frameIndex].timeSec < end) {
                val frame = frames[frameIndex++]
                val energy = frame.rms * frame.rms
                squares += energy
                flux += frame.spectralFlux
                vocal += energy * frame.vocalRatio
                bass += energy * frame.bassRatio
                if (frame.rms >= vocalFloor && frame.vocalRatio >= 0.55) voiced++
            }
            val count = frameIndex - first
            Bar(
                start, end,
                if (count > 0) sqrt(squares / count) else 0.0,
                if (count > 0) flux / count else 0.0,
                if (squares > 0.0) vocal / squares else 0.0,
                if (squares > 0.0) bass / squares else 0.0,
                // 用持续的中频活动近似人声，避免把单次鼓点计为人声。
                count > 0 && voiced.toDouble() / count >= 0.40
            )
        }
    }

    internal fun barStarts(beats: FloatArray, downbeats: FloatArray, durationSec: Double): List<Double> {
        val downbeatTimes = timingPoints(downbeats, durationSec)
        if (downbeatTimes.isNotEmpty()) return downbeatTimes
        // 没有下拍时用首拍和四拍一小节作为后备网格。
        return timingPoints(beats, durationSec).filterIndexed { index, _ -> index % 4 == 0 }
    }

    internal fun timingPoints(times: FloatArray, durationSec: Double): List<Double> =
        times.map { it.toDouble() }.filter { it >= 0.0 && it < durationSec }.distinct().sorted()

    private fun accumulateChroma(
        power: DoubleArray, total: Double, maxPower: Double, frameChroma: DoubleArray, chroma: DoubleArray
    ) {
        frameChroma.fill(0.0)
        var peakEnergy = 0.0
        val firstBin = (55.0 * FRAME / SAMPLE_RATE).roundToInt()
        val lastBin = (4000.0 * FRAME / SAMPLE_RATE).toInt()
        for (bin in firstBin..lastBin) {
            val peak = power[bin]
            if (peak <= maxPower * 0.001 || peak <= power[bin - 1] || peak <= power[bin + 1]) continue
            // 用对数谱峰插值修正 FFT 栅格上的音高误差。
            val left = ln(power[bin - 1].coerceAtLeast(1e-20))
            val center = ln(peak)
            val right = ln(power[bin + 1].coerceAtLeast(1e-20))
            val offset = 0.5 * (left - right) / (left - 2.0 * center + right)
            val hz = (bin + offset) * SAMPLE_RATE / FRAME
            val midi = (69.0 + 12.0 * ln(hz / 440.0) / ln(2.0)).roundToInt()
            frameChroma[midi % 12] += sqrt(peak)
            peakEnergy += peak
        }
        // 宽带噪声和打击瞬态的能量分散，跳过缺少集中谱峰的帧。
        if (peakEnergy > total * 0.20) {
            for (note in chroma.indices) chroma[note] += frameChroma[note]
        }
    }

    private fun estimateKey(chroma: DoubleArray): Key? {
        val mean = chroma.average()
        val centered = DoubleArray(12) { chroma[it] - mean }
        val norm = sqrt(centered.sumOf { it * it })
        if (norm == 0.0) return null
        var bestKey: Key? = null
        var bestScore = 0.45
        for (isMajor in listOf(true, false)) {
            val profile = if (isMajor) majorProfile else minorProfile
            val profileMean = profile.average()
            val template = DoubleArray(12) { profile[it] - profileMean }
            val templateNorm = sqrt(template.sumOf { it * it })
            for (root in 0..11) {
                val dot = centered.indices.sumOf { centered[(it + root) % 12] * template[it] }
                val score = dot / (norm * templateNorm)
                if (score > bestScore) {
                    bestScore = score
                    bestKey = Key(root, isMajor)
                }
            }
        }
        return bestKey
    }
}
