package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

object MixFeatures {
    const val SAMPLE_RATE = 22050
    private const val FRAME = 4096
    private const val HOP = 1024
    private const val HPSS_TIME_RADIUS = 4
    private const val HPSS_FREQ_RADIUS = 8
    private const val VOCAL_FIRST_BIN = (300 * FRAME + SAMPLE_RATE - 1) / SAMPLE_RATE
    private const val VOCAL_LAST_BIN = 3400 * FRAME / SAMPLE_RATE

    data class Frame(
        val timeSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalScore: Double,
        val bassRatio: Double
    )

    data class Bar(
        val startSec: Double,
        val endSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalScore: Double,
        val bassRatio: Double
    )

    data class Key(val root: Int, val isMajor: Boolean) {
        init {
            require(root in 0..11)
        }
    }

    data class Analysis(val frames: List<Frame>, val key: Key?, val loudness: LoudnessAnalysis)

    data class LoudnessWindow(val startSec: Double, val endSec: Double, val lufs: Double)

    data class LoudnessAnalysis(val integratedLufs: Double, val shortTerm: List<LoudnessWindow>) {
        internal fun lufsIn(from: Double, to: Double): Double {
            var power = 0.0
            var count = 0
            for (window in shortTerm) {
                val center = (window.startSec + window.endSec) * 0.5
                if (center >= to) break
                if (center < from) continue
                power += Loudness.powerAt(window.lufs)
                count++
            }
            return if (count > 0) Loudness.lufs(power / count) else integratedLufs
        }
    }

    data class RmsWindow(val startSec: Double, val endSec: Double, val rms: Double)

    fun rmsWindows(samples: FloatArray, channels: Int = 1): List<RmsWindow> = buildList {
        // 短窗能分辨小节内部的静音，也便于比较两首歌在同一输出时刻的电平。
        val block = SAMPLE_RATE / 20
        val frames = frameCount(samples, channels)
        for (start in 0 until frames step block) {
            val end = minOf(start + block, frames)
            val rms = sqrt(meanSquare(samples, start * channels, end * channels))
            add(RmsWindow(start.toDouble() / SAMPLE_RATE, end.toDouble() / SAMPLE_RATE, rms))
        }
    }

    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2.0 * PI * it / FRAME) }
    private val fft = Radix2Fft(FRAME)
    private val majorProfile = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minorProfile = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun firstAudibleSec(samples: FloatArray, channels: Int = 1): Double {
        // 用 10 毫秒的 PCM 窗找片头有效音频。阈值固定在 -60 dBFS，保留安静的前奏。
        val block = SAMPLE_RATE / 100
        val frames = frameCount(samples, channels)
        for (start in 0 until frames step block) {
            val end = minOf(start + block, frames)
            if (meanSquare(samples, start * channels, end * channels) >= 1e-6) {
                val time = start.toDouble() / SAMPLE_RATE
                return if (time < 0.05) 0.0 else time
            }
        }
        return 0.0
    }

    private fun frameCount(samples: FloatArray, channels: Int): Int {
        require(channels in 1..2 && samples.size % channels == 0) { "需要完整的单声道或交错立体声 PCM" }
        return samples.size / channels
    }

    private fun meanSquare(samples: FloatArray, from: Int, to: Int): Double {
        var squares = 0.0
        for (i in from until to) squares += samples[i].toDouble() * samples[i]
        return squares / (to - from)
    }

    /** 400 毫秒响度曲线每 100 毫秒取样一次。没有通过门限的完整窗时，整曲响度为负无穷。 */
    fun loudness(samples: FloatArray, channels: Int = 1, sampleRate: Int = SAMPLE_RATE): LoudnessAnalysis {
        require(sampleRate > 3364) { "采样率不足以计算 K 加权" }
        val frames = frameCount(samples, channels)
        val windowFrames = Loudness.blockFrames(sampleRate)
        if (frames < windowFrames) return LoudnessAnalysis(Double.NEGATIVE_INFINITY, emptyList())
        val hopFrames = (0.1 * sampleRate).roundToInt()
        val left = KWeighting(sampleRate)
        val right = if (channels == 2) KWeighting(sampleRate) else null
        val powers = DoubleArray(1 + (frames - windowFrames) / hopFrames)
        val curve = ArrayList<LoudnessWindow>(powers.size)
        val history = DoubleArray(windowFrames)
        var windowPower = 0.0
        var slot = 0
        var end = windowFrames
        for (frame in 0 until frames) {
            val index = frame * channels
            var power = left.power(samples[index].toDouble())
            // 两个声道的 K 加权能量相加，保留立体声的总响度。
            if (right != null) power += right.power(samples[index + 1].toDouble())
            windowPower += power - history[slot]
            history[slot] = power
            if (++slot == windowFrames) slot = 0
            if (frame + 1 == end) {
                val meanPower = windowPower / windowFrames
                powers[curve.size] = meanPower
                curve.add(LoudnessWindow(
                    (end - windowFrames).toDouble() / sampleRate,
                    end.toDouble() / sampleRate,
                    Loudness.lufs(meanPower)
                ))
                end += hopFrames
            }
        }
        return LoudnessAnalysis(Loudness.integrated(powers), curve)
    }

    /** 接收 22050 Hz 的单声道或交错立体声 PCM。 */
    fun analyze(samples: FloatArray, channels: Int = 1): Analysis {
        val sampleFrames = frameCount(samples, channels)
        val frames = ArrayList<Frame>()
        val real = DoubleArray(FRAME)
        val imaginary = DoubleArray(FRAME)
        val power = DoubleArray(FRAME / 2 + 1)
        val previous = DoubleArray(power.size)
        val chroma = DoubleArray(12)
        val frameChroma = DoubleArray(12)
        val hpss = Hpss()
        fun fillVocalScore(index: Int) {
            val score = hpss.vocalScore(index, frames.lastIndex)
            if (score > 0.0) frames[index] = frames[index].copy(vocalScore = score)
        }
        var offset = 0
        while (offset < sampleFrames) {
            val count = minOf(FRAME, sampleFrames - offset)
            var midEnergy = 0.0
            var sideEnergy = 0.0
            imaginary.fill(0.0)
            // 写入位逆序数组，供迭代 FFT 原地计算。
            for (i in 0 until count) {
                val index = (offset + i) * channels
                val left = samples[index].toDouble()
                val right = if (channels == 2) samples[index + 1].toDouble() else left
                val mid = (left + right) * 0.5
                val side = (left - right) * 0.5
                midEnergy += mid * mid
                sideEnergy += side * side
                real[fft.reversedIndex(i)] = mid * window[i]
            }
            for (i in count until FRAME) real[fft.reversedIndex(i)] = 0.0
            fft.transformBitReversed(real, imaginary)
            val frameIndex = frames.size
            val spectrum = hpss.spectrum(frameIndex)
            val stereoEnergy = midEnergy + sideEnergy
            spectrum.midDominance = when {
                channels == 1 -> 1.0
                stereoEnergy == 0.0 -> 0.0
                else -> ((midEnergy - sideEnergy) / stereoEnergy).coerceIn(0.0, 1.0)
            }
            var flux = 0.0
            var total = 0.0
            var peak = 0.0
            var bass = 0.0
            spectrum.magnitude[0] = abs(real[0])
            for (bin in 1 until power.size) {
                val energy = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                val magnitude = sqrt(energy)
                spectrum.magnitude[bin] = magnitude
                val hz = bin.toDouble() * SAMPLE_RATE / FRAME
                power[bin] = energy
                flux += (magnitude - previous[bin]).coerceAtLeast(0.0) / FRAME
                previous[bin] = magnitude
                total += energy
                peak = maxOf(peak, energy)
                if (hz < 200.0) bass += energy
            }
            val rms = sqrt(stereoEnergy / count)
            if (rms >= 0.002) accumulateChroma(power, total, peak, frameChroma, chroma)
            frames.add(
                Frame(
                    (offset + count / 2.0) / SAMPLE_RATE,
                    rms,
                    flux,
                    0.0,
                    if (total > 0.0) bass / total else 0.0
                )
            )
            if (frameIndex >= HPSS_TIME_RADIUS) fillVocalScore(frameIndex - HPSS_TIME_RADIUS)
            if (count < FRAME) break
            offset += HOP
        }
        for (index in maxOf(0, frames.size - HPSS_TIME_RADIUS) until frames.size) fillVocalScore(index)
        return Analysis(frames, estimateKey(chroma), loudness(samples, channels))
    }

    private class Spectrum {
        val magnitude = DoubleArray(FRAME / 2 + 1)
        var midDominance = 0.0
    }

    private class Hpss {
        // 环形缓冲只保留时间中值所需的频谱，内存占用与歌曲时长无关。
        private val spectra = Array(2 * HPSS_TIME_RADIUS + 1) { Spectrum() }
        private val neighbors = spectra.copyOf()
        private val timeValues = DoubleArray(spectra.size)
        private val frequencyValues = DoubleArray(2 * HPSS_FREQ_RADIUS + 1)

        fun spectrum(index: Int): Spectrum = spectra[index % spectra.size]

        fun vocalScore(index: Int, lastIndex: Int): Double {
            val center = spectrum(index)
            if (center.midDominance == 0.0) return 0.0
            val first = maxOf(0, index - HPSS_TIME_RADIUS)
            val count = minOf(lastIndex, index + HPSS_TIME_RADIUS) - first + 1
            for (i in 0 until count) neighbors[i] = spectrum(first + i)
            val magnitudes = center.magnitude
            var harmonicEnergy = 0.0
            var vocalEnergy = 0.0
            for (bin in magnitudes.indices) {
                if (magnitudes[bin] == 0.0) continue
                for (i in 0 until count) timeValues[i] = neighbors[i].magnitude[bin]
                val harmonic = median(timeValues, count)
                if (harmonic == 0.0) continue
                val from = maxOf(0, bin - HPSS_FREQ_RADIUS)
                val to = minOf(magnitudes.size, bin + HPSS_FREQ_RADIUS + 1)
                magnitudes.copyInto(frequencyValues, endIndex = to, startIndex = from)
                val percussive = median(frequencyValues, to - from)
                // 给打击中值两倍余量。软掩码施加到幅度后再计算能量。
                val harmonicPower = harmonic * harmonic
                val mask = harmonicPower / (harmonicPower + 4 * percussive * percussive)
                val amplitude = magnitudes[bin] * mask
                val energy = amplitude * amplitude
                harmonicEnergy += energy
                if (bin in VOCAL_FIRST_BIN..VOCAL_LAST_BIN) vocalEnergy += energy
            }
            return if (harmonicEnergy > 0.0) vocalEnergy / harmonicEnergy * center.midDominance else 0.0
        }

        private fun median(values: DoubleArray, count: Int): Double {
            values.sort(0, count)
            return (values[(count - 1) / 2] + values[count / 2]) * 0.5
        }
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
            var bass = 0.0
            val vocalScores = ArrayList<Double>()
            while (frameIndex < frames.size && frames[frameIndex].timeSec < end) {
                val frame = frames[frameIndex++]
                val energy = frame.rms * frame.rms
                squares += energy
                flux += frame.spectralFlux
                bass += energy * frame.bassRatio
                vocalScores.add(if (frame.rms >= vocalFloor) frame.vocalScore else 0.0)
            }
            val count = vocalScores.size
            // 取最高的 40% 帧中最低的分数，交给规划器判断人声是否持续。
            vocalScores.sortDescending()
            val vocalScore = if (count > 0) vocalScores[ceil(count * 0.40).toInt() - 1] else 0.0
            Bar(
                start, end,
                if (count > 0) sqrt(squares / count) else 0.0,
                if (count > 0) flux / count else 0.0,
                vocalScore,
                if (squares > 0.0) bass / squares else 0.0
            )
        }
    }

    internal fun withModelVocalScores(bars: List<Bar>, chunks: List<VocalModel.Chunk>?): List<Bar> {
        if (chunks.isNullOrEmpty()) return bars
        return bars.map { bar ->
            var covered = 0.0
            var scoreSeconds = 0.0
            for (chunk in chunks) {
                val seconds = minOf(bar.endSec, chunk.endSec) - maxOf(bar.startSec, chunk.startSec)
                if (seconds > 0.0) {
                    covered += seconds
                    scoreSeconds += seconds * chunk.score
                }
            }
            if (covered == 0.0) bar else {
                val duration = bar.endSec - bar.startSec
                // 小节跨过模型窗口边缘时，未覆盖的部分沿用 HPSS 分数。
                val uncovered = (duration - covered).coerceAtLeast(0.0)
                val score = (scoreSeconds + uncovered * bar.vocalScore) / (covered + uncovered)
                bar.copy(vocalScore = score.coerceIn(0.0, 1.0))
            }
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
