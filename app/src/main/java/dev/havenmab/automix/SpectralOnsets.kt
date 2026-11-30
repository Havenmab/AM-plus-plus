package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 用短窗谱通量找到起音，再在 PCM 上细化到采样位置。 */
internal object SpectralOnsets {
    private const val FRAME = 1024
    private const val HALF = FRAME / 2
    private const val HOP = 256
    private const val HISTORY_RADIUS = 16
    private val fft = Radix2Fft(FRAME)
    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2 * PI * it / FRAME) }

    fun find(pcm: AudioDecoder.Pcm): IntArray {
        val frameCount = (pcm.frames + HOP - 1) / HOP
        val flux = DoubleArray(frameCount)
        val eligible = BooleanArray(frameCount)
        val real = DoubleArray(FRAME)
        val imaginary = DoubleArray(FRAME)
        val previous = DoubleArray(HALF + 1)
        var previousPower = 0.0
        for (frame in 0 until frameCount) {
            val center = frame * HOP
            val start = center - HALF
            for (i in 0 until FRAME) {
                val source = start + i
                val bin = fft.reversedIndex(i)
                val inRange = source in 0 until pcm.frames
                val index = source * pcm.channels
                real[bin] = if (inRange) pcm.samples[index] * window[i] else 0.0
                imaginary[bin] = if (inRange && pcm.channels > 1) pcm.samples[index + 1] * window[i] else 0.0
            }
            fft.transformBitReversed(real, imaginary)
            var increase = 0.0
            var increaseSquared = 0.0
            var totalMagnitude = 0.0
            var power = 0.0
            for (bin in 0..HALF) {
                var binPower = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                if (bin in 1 until HALF && pcm.channels > 1) {
                    // 左右声道打包到复数 FFT，合并镜像频点后保留两路能量。
                    val mirror = FRAME - bin
                    binPower += real[mirror] * real[mirror] + imaginary[mirror] * imaginary[mirror]
                    binPower *= 0.5
                }
                val magnitude = sqrt(binPower)
                val rise = (magnitude - previous[bin]).coerceAtLeast(0.0)
                increase += rise
                increaseSquared += rise * rise
                totalMagnitude += magnitude
                power += binPower
                previous[bin] = magnitude
            }
            flux[frame] = increase
            // 要求能量同时上升且增量分布在多个频点，避免把持续音或补零边缘判成起音。
            val minBins = if (start < 0 || center + HALF > pcm.frames) 64 else 12
            eligible[frame] = increase > maxOf(0.01, totalMagnitude * 0.10) &&
                increase * increase >= minBins * increaseSquared && power > previousPower * 1.10
            previousPower = power
        }

        val onsets = ArrayList<Int>()
        val neighborhood = DoubleArray(2 * HISTORY_RADIUS + 1)
        val minSpacing = (0.025 * pcm.sampleRate).roundToInt()
        var lastFlux = 0.0
        for (frame in flux.indices) {
            val value = flux[frame]
            if (!eligible[frame] || value < flux.getOrElse(frame - 1) { 0.0 } ||
                value <= flux.getOrElse(frame + 1) { 0.0 }
            ) continue
            val from = maxOf(0, frame - HISTORY_RADIUS)
            val to = minOf(flux.size, frame + HISTORY_RADIUS + 1)
            val count = to - from
            flux.copyInto(neighborhood, startIndex = from, endIndex = to)
            val baseline = median(neighborhood, count)
            for (i in 0 until count) neighborhood[i] = abs(neighborhood[i] - baseline)
            if (value <= baseline + 2 * median(neighborhood, count)) continue

            val sample = refine(pcm, frame * HOP)
            val last = onsets.lastOrNull()
            if (last == null || sample - last >= minSpacing) {
                onsets.add(sample)
                lastFlux = value
            } else if (sample >= last && value > lastFlux) {
                onsets[onsets.lastIndex] = sample
                lastFlux = value
            }
        }
        return onsets.toIntArray()
    }

    private fun median(values: DoubleArray, count: Int): Double {
        values.sort(0, count)
        return (values[(count - 1) / 2] + values[count / 2]) * 0.5
    }

    private fun refine(pcm: AudioDecoder.Pcm, center: Int): Int {
        val from = maxOf(0, center - HOP)
        val to = minOf(pcm.frames, center + HALF)
        var strongest = from
        var maxChange = 0.0
        for (frame in from until to) {
            var change = 0.0
            for (channel in 0 until pcm.channels) {
                val index = frame * pcm.channels + channel
                val previous = if (frame == 0) 0f else pcm.samples[index - pcm.channels]
                change += abs(pcm.samples[index] - previous)
            }
            if (change > maxChange) {
                maxChange = change
                strongest = frame
            }
        }
        return strongest
    }
}
