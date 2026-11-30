package dev.havenmab.automix

import java.nio.ShortBuffer

/** 在解码块之间保留上一个采样和重采样相位。 */
internal class Pcm16Resampler(
    private val sourceRate: Int,
    private val sourceChannels: Int,
    private val targetRate: Int,
    private val targetChannels: Int,
    expectedFrames: Int
) {
    private val sourceStep = if (sourceRate % targetRate == 0) sourceRate / targetRate else 0
    private val inverseTargetRate = 1f / targetRate
    private val sourceChannel = IntArray(targetChannels) { if (it < sourceChannels) it else 0 }
    private var input = ShortArray(0)
    private var samples = FloatArray(expectedFrames * targetChannels)
    private var written = 0
    private var previous = FloatArray(targetChannels)
    private var current = FloatArray(targetChannels)
    private var phase = 0

    fun append(buffer: ShortBuffer, frames: Int) {
        if (frames == 0) return
        val count = frames * sourceChannels
        if (count > input.size) input = ShortArray(count)
        val source = input
        buffer.get(source, 0, count)
        // 预留整个解码块的输出空间，采样循环可直接写入局部数组引用。
        val maxOutputFrames = (frames.toLong() * targetRate + sourceRate - 1) / sourceRate
        val required = written + maxOutputFrames.toInt() * targetChannels
        if (required > samples.size) samples = samples.copyOf(maxOf(required, samples.size * 2))
        if (sourceStep != 0) appendIntegerRate(source, frames) else appendFractionalRate(source, count)
    }

    private fun appendIntegerRate(source: ShortArray, frames: Int) {
        // 同采样率与整倍数降采样直接取样，跳过浮点插值。
        val output = samples
        val count = frames * sourceChannels
        val stride = sourceStep * sourceChannels
        var index = phase * sourceChannels
        var write = written
        when (targetChannels) {
            1 -> while (index < count) {
                output[write++] = source[index] * PCM_SCALE
                index += stride
            }
            2 -> {
                val right = sourceChannel[1]
                while (index < count) {
                    output[write++] = source[index] * PCM_SCALE
                    output[write++] = source[index + right] * PCM_SCALE
                    index += stride
                }
            }
            else -> while (index < count) {
                for (channel in 0 until targetChannels) {
                    output[write++] = source[index + sourceChannel[channel]] * PCM_SCALE
                }
                index += stride
            }
        }
        phase = (index - count) / sourceChannels
        written = write
    }

    private fun appendFractionalRate(source: ShortArray, count: Int) {
        val output = samples
        var prev = previous
        var cur = current
        var next = phase
        var write = written
        var index = 0
        if (write == 0) {
            // 首帧对应源时间零，后续每次推进一个输出采样周期。
            for (channel in 0 until targetChannels) {
                val value = source[sourceChannel[channel]] * PCM_SCALE
                prev[channel] = value
                output[write++] = value
            }
            index = sourceChannels
            next = sourceRate
        }
        while (index < count) {
            for (channel in 0 until targetChannels) {
                cur[channel] = source[index + sourceChannel[channel]] * PCM_SCALE
            }
            // 一个输入采样间隔为 targetRate 个相位单位，一个输出间隔为 sourceRate 个单位。
            while (next <= targetRate) {
                val fraction = next * inverseTargetRate
                for (channel in 0 until targetChannels) {
                    val left = prev[channel]
                    output[write++] = left + (cur[channel] - left) * fraction
                }
                next += sourceRate
            }
            next -= targetRate
            index += sourceChannels
            val reusable = prev
            prev = cur
            cur = reusable
        }
        previous = prev
        current = cur
        phase = next
        written = write
    }

    fun finish(): FloatArray = if (written == samples.size) samples else samples.copyOf(written)

    private companion object {
        const val PCM_SCALE = 1f / 32768f
    }
}
