package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

object MixFeatures {
    const val SAMPLE_RATE = 22050
    const val WINDOW_SECONDS = 60
    private const val FRAME = 4096
    private const val HOP = 1024
    private const val HPSS_TIME_RADIUS = 4
    private const val HPSS_FREQ_RADIUS = 8
    private const val VOCAL_FIRST_BIN = (300 * FRAME + SAMPLE_RATE - 1) / SAMPLE_RATE
    private const val VOCAL_LAST_BIN = 3400 * FRAME / SAMPLE_RATE
    private const val MEL_BANDS = 26
    private const val MFCC_COEFFICIENTS = 13
    private const val RMS_BLOCK = SAMPLE_RATE / 20
    internal const val LOW_CROSSOVER_HZ = 250.0
    internal const val HIGH_CROSSOVER_HZ = 4000.0

    data class Frame(
        val timeSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalScore: Double,
        val bassRatio: Double,
        val midRatio: Double? = null
    )

    data class Bar(
        val startSec: Double,
        val endSec: Double,
        val rms: Double,
        val spectralFlux: Double,
        val vocalScore: Double,
        val bassRatio: Double,
        val midRatio: Double? = null
    )

    data class Key(val root: Int, val isMajor: Boolean) {
        init {
            require(root in 0..11)
        }
    }

    data class StructureFrame(val timeSec: Double, val chroma: DoubleArray, val mfcc: DoubleArray)

    data class Analysis(
        val frames: List<Frame>,
        val key: Key?,
        val loudness: LoudnessAnalysis,
        val structureFrames: List<StructureFrame> = emptyList(),
        val rmsWindows: List<RmsWindow> = emptyList(),
        val medianRms: Double? = null
    )

    internal data class SampleWindow(val startFrame: Int, val endFrame: Int) {
        val startSec: Double get() = startFrame.toDouble() / SAMPLE_RATE
        val endSec: Double get() = endFrame.toDouble() / SAMPLE_RATE
    }

    internal fun analysisWindow(sampleFrames: Int, tail: Boolean): SampleWindow {
        val length = minOf(sampleFrames, WINDOW_SECONDS * SAMPLE_RATE)
        return if (tail) SampleWindow(sampleFrames - length, sampleFrames) else SampleWindow(0, length)
    }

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

    fun rmsWindows(samples: FloatArray, channels: Int = 1): List<RmsWindow> =
        rmsWindows(samples, channels, SampleWindow(0, frameCount(samples, channels)))

    internal fun rmsWindows(samples: FloatArray, channels: Int, range: SampleWindow): List<RmsWindow> = buildList {
        // 短窗能分辨小节内部的静音，也便于比较两首歌在同一输出时刻的电平。
        for (start in range.startFrame until range.endFrame step RMS_BLOCK) {
            val end = minOf(start + RMS_BLOCK, range.endFrame)
            val rms = sqrt(meanSquare(samples, start * channels, end * channels))
            add(RmsWindow(start.toDouble() / SAMPLE_RATE, end.toDouble() / SAMPLE_RATE, rms))
        }
    }

    private class RmsAccumulator(private val frames: Int, private val range: SampleWindow, private val channels: Int) {
        private val levels = DoubleArray(if (frames == 0) 0 else (frames - 1) / RMS_BLOCK + 1)
        val windows = ArrayList<RmsWindow>()
        private var start = 0
        private var end = minOf(frames, RMS_BLOCK)
        private var squares = 0.0

        fun add(frame: Int, left: Double, right: Double) {
            squares += left * left + right * right
            if (frame + 1 != end) return
            val rms = sqrt(squares / ((end - start) * channels))
            levels[start / RMS_BLOCK] = rms
            val first = maxOf(start, range.startFrame)
            val last = minOf(end, range.endFrame)
            if (first < last) windows.add(RmsWindow(first.toDouble() / SAMPLE_RATE, last.toDouble() / SAMPLE_RATE, rms))
            start = end
            end = minOf(frames, end + RMS_BLOCK)
            squares = 0.0
        }

        fun median(): Double? {
            if (levels.isEmpty()) return null
            levels.sort()
            return (levels[(levels.size - 1) / 2] + levels[levels.size / 2]) * 0.5
        }
    }

    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2.0 * PI * it / FRAME) }
    private val fft = Radix2Fft(FRAME)
    private val majorProfile = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minorProfile = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun firstAudibleSec(samples: FloatArray, channels: Int = 1): Double =
        firstAudibleSec(samples, channels, SampleWindow(0, frameCount(samples, channels)))

    internal fun firstAudibleSec(samples: FloatArray, channels: Int, range: SampleWindow): Double {
        // 用 10 毫秒的 PCM 窗找片头有效音频。阈值固定在 -60 dBFS，保留安静的前奏。
        var start = range.startFrame
        var block = 1L
        while (start < range.endFrame) {
            val end = minOf(range.startFrame + block * SAMPLE_RATE / 100, range.endFrame.toLong()).toInt()
            if (meanSquare(samples, start * channels, end * channels) >= 1e-6) {
                val time = start.toDouble() / SAMPLE_RATE
                return if (time < 0.05) 0.0 else time
            }
            start = end
            block++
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
    fun loudness(samples: FloatArray, channels: Int = 1, sampleRate: Int = SAMPLE_RATE): LoudnessAnalysis =
        loudness(samples, channels, sampleRate, SampleWindow(0, frameCount(samples, channels)))

    private fun loudness(
        samples: FloatArray, channels: Int, sampleRate: Int, range: SampleWindow, rms: RmsAccumulator? = null
    ): LoudnessAnalysis {
        require(sampleRate > 3364) { "采样率不足以计算 K 加权" }
        val frames = frameCount(samples, channels)
        val windowFrames = Loudness.blockFrames(sampleRate)
        if (frames < windowFrames && rms == null) return LoudnessAnalysis(Double.NEGATIVE_INFINITY, emptyList())
        val hopFrames = (0.1 * sampleRate).roundToInt()
        val left = KWeighting(sampleRate)
        val right = if (channels == 2) KWeighting(sampleRate) else null
        val powers = DoubleArray(if (frames < windowFrames) 0 else 1 + (frames - windowFrames) / hopFrames)
        val curve = ArrayList<LoudnessWindow>()
        val history = DoubleArray(windowFrames)
        var windowPower = 0.0
        var slot = 0
        var end = windowFrames
        var block = 0
        for (frame in 0 until frames) {
            val index = frame * channels
            val leftSample = samples[index].toDouble()
            val rightSample = if (right != null) samples[index + 1].toDouble() else 0.0
            rms?.add(frame, leftSample, rightSample)
            var power = left.power(leftSample)
            // 两个声道的 K 加权能量相加，保留立体声的总响度。
            if (right != null) power += right.power(rightSample)
            windowPower += power - history[slot]
            history[slot] = power
            if (++slot == windowFrames) slot = 0
            if (frame + 1 == end) {
                val meanPower = windowPower / windowFrames
                powers[block++] = meanPower
                // 整曲门控响度用于增益匹配，短期曲线只保留过渡窗口中的采样。
                val center = end - windowFrames / 2.0
                if (center >= range.startFrame && center < range.endFrame) {
                    curve.add(LoudnessWindow(
                        (end - windowFrames).toDouble() / sampleRate,
                        end.toDouble() / sampleRate,
                        Loudness.lufs(meanPower)
                    ))
                }
                end += hopFrames
            }
        }
        return LoudnessAnalysis(Loudness.integrated(powers), curve)
    }

    /** 接收 22050 Hz 的单声道或交错立体声 PCM。 */
    fun analyze(samples: FloatArray, channels: Int = 1): Analysis =
        analyzeWindow(samples, channels, SampleWindow(0, frameCount(samples, channels)))

    internal fun analyzeWindow(
        samples: FloatArray,
        channels: Int,
        range: SampleWindow,
        modelChunks: List<VocalModel.Chunk> = emptyList(),
        collectStructure: Boolean = false,
        onHpssFrame: (() -> Unit)? = null
    ): Analysis {
        val sampleFrames = frameCount(samples, channels)
        require(range.startFrame in 0..range.endFrame && range.endFrame <= sampleFrames)
        fun result(frames: List<Frame>, key: Key?, structure: List<StructureFrame> = emptyList()): Analysis {
            // 在既有的整曲响度循环中同时保留 RMS 中位数和过渡窗口内的短窗电平。
            val rms = RmsAccumulator(sampleFrames, range, channels)
            val loudness = loudness(samples, channels, SAMPLE_RATE, range, rms)
            return Analysis(frames, key, loudness, structure, rms.windows, rms.median())
        }
        val lastIndex = when {
            sampleFrames == 0 -> -1
            sampleFrames < FRAME -> 0
            else -> (sampleFrames - FRAME) / HOP + 1
        }
        fun sampleCount(index: Int) = minOf(FRAME, sampleFrames - index * HOP)
        fun frameCenter(index: Int) = index * HOP + sampleCount(index) / 2.0
        fun firstAtOrAfter(sample: Int): Int {
            var lo = 0
            var hi = lastIndex + 1
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (frameCenter(mid) < sample) lo = mid + 1 else hi = mid
            }
            return lo
        }
        // 窗口复用整曲的帧网格，谱通量与 HPSS 在边缘仍可读取相邻帧。
        val first = firstAtOrAfter(range.startFrame)
        val end = firstAtOrAfter(range.endFrame)
        if (first == end) return result(emptyList(), null)
        val frames = ArrayList<Frame>(end - first)
        val fallback = BooleanArray(end - first) {
            !hasModelScore(modelChunks, frameCenter(first + it) / SAMPLE_RATE)
        }
        val hpss = if (fallback.any { it }) Hpss() else null
        val contextStart = maxOf(0, first - if (hpss != null) HPSS_TIME_RADIUS else 1)
        val contextEnd = minOf(lastIndex, end - 1 + if (hpss != null) HPSS_TIME_RADIUS else 0)
        val real = DoubleArray(FRAME)
        val imaginary = DoubleArray(FRAME)
        val power = DoubleArray(FRAME / 2 + 1)
        val previous = DoubleArray(power.size)
        val chroma = DoubleArray(12)
        val frameChroma = DoubleArray(12)
        val structureFrames = if (collectStructure) ArrayList<StructureFrame>(end - first) else null
        val mfcc = if (collectStructure) Mfcc() else null
        fun fillVocalScore(index: Int) {
            if (hpss == null || index !in first until end || !fallback[index - first]) return
            onHpssFrame?.invoke()
            val score = hpss.vocalScore(index, lastIndex)
            val localIndex = index - first
            if (score > 0.0) frames[localIndex] = frames[localIndex].copy(vocalScore = score)
        }
        for (frameIndex in contextStart..contextEnd) {
            val offset = frameIndex * HOP
            val count = sampleCount(frameIndex)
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
            val spectrum = hpss?.spectrum(frameIndex)
            val stereoEnergy = midEnergy + sideEnergy
            if (spectrum != null) {
                spectrum.midDominance = when {
                    channels == 1 -> 1.0
                    stereoEnergy == 0.0 -> 0.0
                    else -> ((midEnergy - sideEnergy) / stereoEnergy).coerceIn(0.0, 1.0)
                }
                spectrum.magnitude[0] = abs(real[0])
            }
            var flux = 0.0
            var total = 0.0
            var peak = 0.0
            var bass = 0.0
            var midBand = 0.0
            for (bin in 1 until power.size) {
                val energy = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                val magnitude = sqrt(energy)
                if (spectrum != null) spectrum.magnitude[bin] = magnitude
                val hz = bin.toDouble() * SAMPLE_RATE / FRAME
                power[bin] = energy
                flux += (magnitude - previous[bin]).coerceAtLeast(0.0) / FRAME
                previous[bin] = magnitude
                total += energy
                peak = maxOf(peak, energy)
                if (hz < 200.0) bass += energy
                if (hz >= LOW_CROSSOVER_HZ && hz < HIGH_CROSSOVER_HZ) midBand += energy
            }
            if (frameIndex in first until end) {
                val timeSec = frameCenter(frameIndex) / SAMPLE_RATE
                val rms = sqrt(stereoEnergy / count)
                val tonal = rms >= 0.002 && extractChroma(power, total, peak, frameChroma)
                if (tonal) {
                    for (note in chroma.indices) chroma[note] += frameChroma[note]
                }
                if (structureFrames != null && mfcc != null && midEnergy / count >= 0.002 * 0.002) {
                    val chromaSum = if (tonal) frameChroma.sum() else 0.0
                    val pitchClasses = DoubleArray(12) { if (chromaSum > 0.0) frameChroma[it] / chromaSum else 0.0 }
                    structureFrames.add(StructureFrame(timeSec, pitchClasses, mfcc.extract(power)))
                }
                frames.add(
                    Frame(
                        timeSec,
                        rms,
                        flux,
                        0.0,
                        if (total > 0.0) bass / total else 0.0,
                        if (total > 0.0) midBand / total else null
                    )
                )
            }
            fillVocalScore(frameIndex - HPSS_TIME_RADIUS)
        }
        for (index in maxOf(first, contextEnd - HPSS_TIME_RADIUS + 1) until end) fillVocalScore(index)
        return result(frames, estimateKey(chroma), structureFrames.orEmpty())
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

    internal fun aggregateBars(
        frames: List<Frame>,
        beats: FloatArray,
        downbeats: FloatArray,
        durationSec: Double,
        fromSec: Double = 0.0,
        toSec: Double = durationSec,
        modelChunks: List<VocalModel.Chunk> = emptyList()
    ): List<Bar> {
        if (durationSec <= 0.0 || !durationSec.isFinite() || fromSec >= toSec) return emptyList()
        val boundaries = listOf(fromSec) + barStarts(beats, downbeats, durationSec)
            .filter { it > fromSec && it < toSec } + toSec
        val levels = frames.map { it.rms }.sorted()
        val reference = if (levels.isEmpty()) 0.0 else levels[(levels.lastIndex * 0.85).toInt()]
        val vocalFloor = maxOf(0.002, reference * 0.12)
        var frameIndex = frames.indexOfFirst { it.timeSec >= fromSec }.let { if (it >= 0) it else frames.size }
        val bars = boundaries.zipWithNext { start, end ->
            var squares = 0.0
            var flux = 0.0
            var bass = 0.0
            var midBand = 0.0
            var midBandWeight = 0.0
            var count = 0
            val fallbackScores = ArrayList<Double>()
            while (frameIndex < frames.size && frames[frameIndex].timeSec < end) {
                val frame = frames[frameIndex++]
                val energy = frame.rms * frame.rms
                squares += energy
                flux += frame.spectralFlux
                bass += energy * frame.bassRatio
                frame.midRatio?.let {
                    midBand += energy * it
                    midBandWeight += energy
                }
                count++
                if (!hasModelScore(modelChunks, frame.timeSec)) {
                    fallbackScores.add(if (frame.rms >= vocalFloor) frame.vocalScore else 0.0)
                }
            }
            // 只从未覆盖的帧取分位数，随后按小节内的覆盖时长合并模型分数。
            fallbackScores.sortDescending()
            val vocalScore = if (fallbackScores.isEmpty()) 0.0 else
                fallbackScores[ceil(fallbackScores.size * 0.40).toInt() - 1]
            Bar(
                start, end,
                if (count > 0) sqrt(squares / count) else 0.0,
                if (count > 0) flux / count else 0.0,
                vocalScore,
                if (squares > 0.0) bass / squares else 0.0,
                if (midBandWeight > 0.0) midBand / midBandWeight else null
            )
        }
        return withModelVocalScores(bars, modelChunks)
    }

    private fun hasModelScore(chunks: List<VocalModel.Chunk>, timeSec: Double): Boolean =
        chunks.any { timeSec >= it.startSec && timeSec < it.endSec }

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

    private fun extractChroma(power: DoubleArray, total: Double, maxPower: Double, frameChroma: DoubleArray): Boolean {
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
        return peakEnergy > total * 0.20
    }

    private data class MelFilter(val firstBin: Int, val weights: DoubleArray)

    private val melFilters by lazy {
        val low = ln(1.0 + 40.0 / 700.0)
        val high = ln(1.0 + 8000.0 / 700.0)
        val bins = DoubleArray(MEL_BANDS + 2) { index ->
            val mel = low + (high - low) * index / (MEL_BANDS + 1)
            700.0 * (exp(mel) - 1.0) * FRAME / SAMPLE_RATE
        }
        Array(MEL_BANDS) { band ->
            val left = bins[band]
            val center = bins[band + 1]
            val right = bins[band + 2]
            val firstBin = ceil(left).toInt()
            val weights = DoubleArray(right.toInt() - firstBin + 1) { offset ->
                val bin = firstBin + offset
                minOf((bin - left) / (center - left), (right - bin) / (right - center))
            }
            MelFilter(firstBin, weights)
        }
    }

    private val melDct by lazy {
        // 省略表示总体电平的第 0 项，保留描述频谱形状的第 1 至 13 项。
        Array(MFCC_COEFFICIENTS) { coefficient ->
            DoubleArray(MEL_BANDS) { band ->
                sqrt(2.0 / MEL_BANDS) * cos(PI * (coefficient + 1) * (band + 0.5) / MEL_BANDS)
            }
        }
    }

    private class Mfcc {
        private val bands = DoubleArray(MEL_BANDS)

        fun extract(power: DoubleArray): DoubleArray {
            for ((band, filter) in melFilters.withIndex()) {
                bands[band] = filter.weights.indices.sumOf { power[filter.firstBin + it] * filter.weights[it] }
            }
            val floor = (bands.max() * 1e-6).coerceAtLeast(1e-20)
            for (band in bands.indices) bands[band] = ln(bands[band].coerceAtLeast(floor))
            return DoubleArray(MFCC_COEFFICIENTS) { coefficient ->
                val weights = melDct[coefficient]
                bands.indices.sumOf { bands[it] * weights[it] }
            }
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
