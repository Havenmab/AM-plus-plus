package dev.havenmab.automix

import java.nio.ShortBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import kotlin.math.abs

class Pcm16ResamplerTest {
    @Test
    fun keepsIntegerRatePhaseAcrossOddDecoderBlocks() {
        val source = ShortArray(24) { (it * 19 - 200).toShort() }
        for (rate in listOf(44100, 22050)) {
            val resampler = Pcm16Resampler(44100, 2, rate, 2, expectedFrames = 1)
            for ((from, frames) in listOf(0 to 3, 3 to 1, 4 to 5, 9 to 3)) {
                resampler.append(ShortBuffer.wrap(source, from * 2, frames * 2), frames)
            }
            val stride = 44100 / rate
            val expected = FloatArray(source.size / stride) { i -> source[(i / 2) * stride * 2 + i % 2] / 32768f }
            assertArrayEquals(expected, resampler.finish(), 0f)
        }
    }

    @Test
    fun interpolatesUsingAnIntegerPhaseAcrossDecoderBlocks() {
        val source = ShortArray(4000) { ((it * it * 97) % 32768 - 16384).toShort() }
        for ((inputRate, outputRate) in listOf(48000 to 22050, 22050 to 44100)) {
            val resampler = Pcm16Resampler(inputRate, 1, outputRate, 2, expectedFrames = 1)
            for ((from, frames) in listOf(0 to 1, 1 to 135, 136 to 2048, 2184 to 1816)) {
                resampler.append(ShortBuffer.wrap(source, from, frames), frames)
            }
            val output = resampler.finish()
            val expectedFrames = ((source.lastIndex.toLong() * outputRate) / inputRate).toInt() + 1
            check(output.size == expectedFrames * 2)
            for (frame in 0 until expectedFrames) {
                val position = frame.toDouble() * inputRate / outputRate
                val left = position.toInt()
                val right = minOf(left + 1, source.lastIndex)
                val expected = (source[left] + (source[right] - source[left]) * (position - left)) / 32768
                check(abs(expected - output[frame * 2]) < 2e-7)
                check(output[frame * 2] == output[frame * 2 + 1])
            }
        }
    }
}
