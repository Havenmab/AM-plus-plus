package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 相位声码器，以频谱峰的瞬时频率推进相位，并用 identity phase locking
 * 保留同一谱峰附近频点之间的相对相位，减轻逐频点推进造成的音色涂抹。
 * 检测到的起音用一窗长的淡入和淡出与连续合成结果相接，保留鼓点的相位和位置。
 * 保留原有的 Wsola.stretch 调用入口。
 */
object Wsola {
    private const val FRAME = 2048
    private const val HOP = 512
    private const val HALF = FRAME / 2
    private const val TWO_PI = 2.0 * PI
    private val fft = Radix2Fft(FRAME)
    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(TWO_PI * it / FRAME) }
    private val windowSquared = DoubleArray(FRAME) { window[it] * window[it] }
    private val binFrequency = DoubleArray(HALF + 1) { TWO_PI * it / FRAME }

    private class Spectrum {
        val real = DoubleArray(FRAME)
        val imaginary = DoubleArray(FRAME)
    }

    fun stretch(pcm: AudioDecoder.Pcm, factor: Double): AudioDecoder.Pcm {
        val stretch = if (factor.isNaN()) 1.0 else factor.coerceIn(0.8, 1.25)
        val inFrames = pcm.frames
        if (stretch == 1.0 || inFrames < 2) return pcm
        val outFrames = (inFrames * stretch).roundToInt()
        val channels = pcm.channels
        val output = FloatArray(outFrames * channels)
        val weights = FloatArray(outFrames)
        var current = Array(channels) { Spectrum() }
        var previous = Array(channels) { Spectrum() }
        val inverse = Spectrum()
        val power = DoubleArray(HALF + 1)
        val phaseShift = DoubleArray(HALF + 1)
        val rotationReal = DoubleArray(HALF + 1)
        val rotationImaginary = DoubleArray(HALF + 1)
        val peaks = IntArray(HALF + 1)
        // 窗居中并在 PCM 边界补零，输出轴从第一个原始采样位置开始。
        var outCenter = 0
        var previousCenter = 0
        while (outCenter - HOP < outFrames) {
            val inCenter = (outCenter / stretch).roundToInt()
            val inStart = inCenter - HALF
            for (channel in 0 until channels) {
                val spectrum = current[channel]
                spectrum.imaginary.fill(0.0)
                for (i in 0 until FRAME) {
                    val frame = inStart + i
                    val sample = if (frame in 0 until inFrames) pcm.samples[frame * channels + channel] else 0f
                    spectrum.real[fft.reversedIndex(i)] = sample * window[i]
                }
                fft.transformBitReversed(spectrum.real, spectrum.imaginary)
            }

            if (outCenter > 0) {
                lockPhaseRegions(current, previous, inCenter - previousCenter, power, peaks, phaseShift)
            }
            var lastShift = 0.0
            var rotationCos = 1.0
            var rotationSin = 0.0
            for (bin in 1 until HALF) {
                val shift = phaseShift[bin]
                if (shift != lastShift) {
                    rotationCos = cos(shift)
                    rotationSin = sin(shift)
                    lastShift = shift
                }
                rotationReal[bin] = rotationCos
                rotationImaginary[bin] = rotationSin
            }

            val outStart = outCenter - HALF
            val from = maxOf(0, -outStart)
            val to = minOf(FRAME, outFrames - outStart)
            val nyquist = fft.reversedIndex(HALF)
            val nyquistSign = if ((outCenter - inCenter) % 2 == 0) 1.0 else -1.0
            for (i in from until to) weights[outStart + i] += windowSquared[i].toFloat()
            for (channel in 0 until channels) {
                val spectrum = current[channel]
                // 直流和奈奎斯特频点保持实数，后者的符号随采样奇偶变化。
                inverse.real[0] = spectrum.real[0]
                inverse.imaginary[0] = 0.0
                inverse.real[nyquist] = spectrum.real[HALF] * nyquistSign
                inverse.imaginary[nyquist] = 0.0
                // 其余频点按共轭对称填入，保证逆变换输出为实数。
                for (bin in 1 until HALF) {
                    val c = rotationReal[bin]
                    val s = rotationImaginary[bin]
                    val r = spectrum.real[bin]
                    val i = spectrum.imaginary[bin]
                    val rotatedReal = r * c - i * s
                    val rotatedImaginary = r * s + i * c
                    val positive = fft.reversedIndex(bin)
                    val negative = fft.reversedIndex(FRAME - bin)
                    inverse.real[positive] = rotatedReal
                    inverse.real[negative] = rotatedReal
                    inverse.imaginary[positive] = rotatedImaginary
                    inverse.imaginary[negative] = -rotatedImaginary
                }
                fft.transformBitReversed(inverse.real, inverse.imaginary, inverse = true)
                for (i in from until to) {
                    output[(outStart + i) * channels + channel] += (inverse.real[i] * window[i]).toFloat()
                }
            }
            previousCenter = inCenter
            val reusable = previous
            previous = current
            current = reusable
            outCenter += HOP
        }

        // 分析窗和合成窗各施加一次，用平方窗的叠加权重归一化。
        for (frame in 0 until outFrames) {
            for (channel in 0 until channels) output[frame * channels + channel] /= weights[frame]
        }
        blendOnsets(pcm, output, stretch)
        return AudioDecoder.Pcm(output, pcm.sampleRate, channels)
    }

    private fun blendOnsets(pcm: AudioDecoder.Pcm, output: FloatArray, stretch: Double) {
        val onsets = SpectralOnsets.find(pcm)
        val centers = IntArray(onsets.size) { (onsets[it] * stretch).roundToInt() }
        val outFrames = output.size / pcm.channels
        for ((index, onset) in onsets.withIndex()) {
            val center = centers[index]
            if (center >= outFrames) continue
            // 紧邻的起音在两者中点收回淡化，避免从一个采样偏移跳到另一个。
            val leftLimit = if (index > 0) (center - centers[index - 1]) / 2 else FRAME
            val rightLimit = if (index + 1 < centers.size) (centers[index + 1] - center) / 2 else FRAME
            val left = minOf(FRAME, leftLimit, center, onset)
            val right = minOf(FRAME, rightLimit, outFrames - 1 - center, pcm.frames - 1 - onset)
            for (offset in -left..right) {
                val ramp = if (offset < 0) left else right
                val blend = if (offset == 0) 1f else (0.5 + 0.5 * cos(PI * abs(offset) / ramp)).toFloat()
                // 相位差归零且窗中心贴住起音时，归一化合成等价于直接读对应的原始采样。
                val from = (onset + offset) * pcm.channels
                val to = (center + offset) * pcm.channels
                for (channel in 0 until pcm.channels) {
                    val filtered = output[to + channel]
                    output[to + channel] = filtered + (pcm.samples[from + channel] - filtered) * blend
                }
            }
        }
    }

    private fun lockPhaseRegions(
        current: Array<Spectrum>,
        previous: Array<Spectrum>,
        analysisHop: Int,
        power: DoubleArray,
        peaks: IntArray,
        phaseShift: DoubleArray
    ) {
        power.fill(0.0)
        for (spectrum in current) {
            for (bin in 0..HALF) {
                val real = spectrum.real[bin]
                val imaginary = spectrum.imaginary[bin]
                power[bin] += real * real + imaginary * imaginary
            }
        }
        var peakCount = 0
        if (power[0] > power[1]) peaks[peakCount++] = 0
        for (bin in 1 until HALF) {
            if (power[bin] >= power[bin - 1] && power[bin] > power[bin + 1]) peaks[peakCount++] = bin
        }
        if (power[HALF] > power[HALF - 1]) peaks[peakCount++] = HALF
        if (peakCount == 0) {
            phaseShift.fill(0.0)
            return
        }

        var first = 0
        for (index in 0 until peakCount) {
            val peak = peaks[index]
            var crossReal = 0.0
            var crossImaginary = 0.0
            // 累加各声道帧间互谱，反相立体声也能估计相位推进且保持声道间相位差。
            for (channel in current.indices) {
                val real = current[channel].real[peak]
                val imaginary = current[channel].imaginary[peak]
                val prevReal = previous[channel].real[peak]
                val prevImaginary = previous[channel].imaginary[peak]
                crossReal += real * prevReal + imaginary * prevImaginary
                crossImaginary += imaginary * prevReal - real * prevImaginary
            }
            val shift = if (peak == 0 || (crossReal == 0.0 && crossImaginary == 0.0)) {
                0.0
            } else {
                val expected = binFrequency[peak] * analysisHop
                val residual = wrapPhase(atan2(crossImaginary, crossReal) - expected)
                val instantaneous = binFrequency[peak] + residual / analysisHop
                // 上一帧的修正加上两个跳距的相位推进差。
                wrapPhase(phaseShift[peak] + instantaneous * (HOP - analysisHop))
            }
            val end = if (index + 1 < peakCount) (peak + peaks[index + 1]) / 2 + 1 else HALF + 1
            phaseShift.fill(shift, first, end)
            first = end
        }
    }

    private fun wrapPhase(phase: Double): Double = phase - TWO_PI * round(phase / TWO_PI)
}
