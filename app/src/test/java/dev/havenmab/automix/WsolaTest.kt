package dev.havenmab.automix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class WsolaTest {
    private val sampleRate = 44100

    @Test
    fun preservesPitchWhenSpeedingUpAndSlowingDown() {
        val input = sine()
        for (factor in listOf(0.9, 1.1)) {
            val output = Wsola.stretch(input, factor)
            val frequency = (350..530).maxByOrNull { toneLevel(output, it.toDouble()) }!!
            assertTrue("倍率 $factor 的主频为 $frequency Hz", abs(frequency - 440) < 440 * 0.02)
        }
    }

    @Test
    fun outputLengthMatchesRequestedFactor() {
        val input = sine(frames = 19_337, channels = 2)
        for (factor in listOf(0.8, 0.9, 1.0, 1.0005, 1.1, 1.25)) {
            val output = Wsola.stretch(input, factor)
            val expected = (input.frames * factor).roundToInt()
            assertTrue("倍率 $factor 的输出为 ${output.frames} 帧，应为 $expected", abs(output.frames - expected) <= 2)
            assertEquals(input.channels, output.channels)
            assertEquals(input.sampleRate, output.sampleRate)
        }
    }

    @Test
    fun keepsAmplitudeContinuousAndFinite() {
        val input = sine()
        val reference = rms(input.samples, 0, input.samples.size)
        for (factor in listOf(0.8, 0.9, 1.1, 1.25)) {
            val samples = Wsola.stretch(input, factor).samples
            assertTrue(samples.all { it.isFinite() })
            assertLevelClose(reference, rms(samples, 0, samples.size))
            // 按块检查首尾和中间，避免平均 RMS 掩盖掉音。
            val blocks = 20
            for (i in 0 until blocks) {
                assertLevelClose(reference, rms(samples, samples.size * i / blocks, samples.size * (i + 1) / blocks))
            }
        }
    }

    @Test
    fun retainsBothLowAndHighTones() {
        val frequencies = listOf(110.0, 691.0, 3197.0, 7975.0)
        val samples = FloatArray(sampleRate) { frame ->
            frequencies.sumOf { hz -> 0.1 * sin(2.0 * PI * hz * frame / sampleRate) }.toFloat()
        }
        val input = AudioDecoder.Pcm(samples, sampleRate, 1)
        for (factor in listOf(0.9, 1.1)) {
            val output = Wsola.stretch(input, factor)
            for (hz in frequencies) assertLevelClose(toneLevel(input, hz), toneLevel(output, hz))
        }
    }

    @Test
    fun preservesNyquistToneAcrossOddAnalysisHops() {
        val samples = FloatArray(sampleRate) { if (it % 2 == 0) 0.4f else -0.4f }
        val input = AudioDecoder.Pcm(samples, sampleRate, 1)
        for (factor in listOf(0.9, 1.1)) {
            val output = Wsola.stretch(input, factor)
            val start = output.frames / 10
            val end = output.frames - start
            var amplitude = 0.0
            for (i in start until end) amplitude += if (i % 2 == 0) output.samples[i] else -output.samples[i]
            assertLevelClose(0.4, amplitude / (end - start))
        }
    }

    @Test
    fun preservesStereoPhase() {
        for (factor in listOf(0.9, 1.1)) {
            for (polarity in listOf(1, -1)) {
                val output = Wsola.stretch(sine(channels = 2, rightPolarity = polarity), factor)
                var cross = 0.0
                var leftPower = 0.0
                var rightPower = 0.0
                for (frame in 0 until output.frames) {
                    val left = output.samples[frame * 2].toDouble()
                    val right = output.samples[frame * 2 + 1].toDouble()
                    cross += left * right
                    leftPower += left * left
                    rightPower += right * right
                }
                val correlation = cross / sqrt(leftPower * rightPower)
                assertTrue("声道极性 $polarity，相关系数 $correlation", polarity * correlation > 0.99)
                assertTrue(toneLevel(output, 440.0) > 0.4)
            }
        }
    }

    @Test
    fun handlesShortInput() {
        for (factor in listOf(0.8, 1.25)) {
            val empty = AudioDecoder.Pcm(floatArrayOf(), sampleRate, 1)
            val oneFrame = AudioDecoder.Pcm(floatArrayOf(0.25f, -0.125f), sampleRate, 2)
            assertEquals(0, Wsola.stretch(empty, factor).frames)
            assertArrayEquals(oneFrame.samples, Wsola.stretch(oneFrame, factor).samples, 0f)
            val short = sine(frames = 11, channels = 2)
            val output = Wsola.stretch(short, factor)
            assertEquals((short.frames * factor).roundToInt(), output.frames)
            assertTrue(output.samples.all { it.isFinite() })
        }
    }

    @Test
    fun clampsOutOfRangeFactors() {
        val input = sine(frames = 8001)
        val min = Wsola.stretch(input, 0.8)
        val max = Wsola.stretch(input, 1.25)
        for (factor in listOf(0.2, Double.NEGATIVE_INFINITY)) {
            assertArrayEquals(min.samples, Wsola.stretch(input, factor).samples, 0f)
        }
        for (factor in listOf(2.0, Double.POSITIVE_INFINITY)) {
            assertArrayEquals(max.samples, Wsola.stretch(input, factor).samples, 0f)
        }
        assertArrayEquals(input.samples, Wsola.stretch(input, Double.NaN).samples, 0f)
    }

    @Test
    fun preservesClickTrainTimingPeaksAndCrestFactor() {
        val clicks = IntArray(6) { sampleRate / 7 + it * sampleRate / 2 }
        val samples = FloatArray(3 * sampleRate * 2)
        for ((i, click) in clicks.withIndex()) {
            samples[2 * click] = 0.7f + i * 0.03f
            samples[2 * click + 1] = -samples[2 * click]
        }
        val input = AudioDecoder.Pcm(samples, sampleRate, 2)
        assertArrayEquals(clicks, SpectralOnsets.find(input))
        for (factor in listOf(0.9, 1.1)) {
            val output = Wsola.stretch(input, factor)
            for (click in clicks) {
                val expected = (click * factor).roundToInt()
                val search = (expected - sampleRate / 100)..(expected + sampleRate / 100)
                val actual = search.maxBy { abs(output.samples[2 * it]) }
                assertTrue("倍率 $factor，脉冲偏差 ${actual - expected} 个采样", abs(actual - expected) < sampleRate * 0.005)
                assertTrue(abs(output.samples[2 * actual]) > 0.85 * samples[2 * click])
                assertEquals(-output.samples[2 * actual], output.samples[2 * actual + 1], 1e-6f)
            }
            assertTrue(crestFactor(output.samples) > 0.85 * crestFactor(samples))
        }
    }

    @Test
    fun keepsThePreviousPhaseVocoderOutputOnASustainedSine() {
        val input = sine()
        assertTrue(SpectralOnsets.find(input).isEmpty())
        val checkpoints = intArrayOf(41, 513, 2467, 9001, 17821, 34567, 39301)
        // 来自加入起音保护前的声码器，覆盖首尾及窗内的不同相位。
        val before = listOf(
            floatArrayOf(0.266397655f, 0.351332277f, -0.343919367f, -0.461879998f, -0.461876899f, -0.311811239f, 0.355608791f),
            floatArrayOf(0.215702295f, 0.330634743f, -0.312327743f, -0.476285666f, -0.476289392f, -0.343436360f, 0.323873699f)
        )
        for ((i, factor) in listOf(0.9, 1.1).withIndex()) {
            val output = Wsola.stretch(input, factor).samples
            val measured = FloatArray(checkpoints.size) { output[checkpoints[it]] }
            assertArrayEquals(before[i], measured, 2e-6f)
        }
    }

    private fun crestFactor(samples: FloatArray): Double = samples.maxOf { abs(it) } / rms(samples, 0, samples.size)

    private fun sine(
        frames: Int = sampleRate, channels: Int = 1, rightPolarity: Int = 1
    ): AudioDecoder.Pcm {
        val samples = FloatArray(frames * channels) { i ->
            val value = 0.5 * sin(2.0 * PI * 440.0 * (i / channels) / sampleRate)
            (if (i % channels == 1) value * rightPolarity else value).toFloat()
        }
        return AudioDecoder.Pcm(samples, sampleRate, channels)
    }

    private fun toneLevel(pcm: AudioDecoder.Pcm, hz: Double): Double {
        val start = pcm.frames / 10
        val end = pcm.frames - start
        val coefficient = 2.0 * cos(2.0 * PI * hz / pcm.sampleRate)
        var previous = 0.0
        var beforePrevious = 0.0
        for (frame in start until end) {
            val state = pcm.samples[frame * pcm.channels] + coefficient * previous - beforePrevious
            beforePrevious = previous
            previous = state
        }
        val power = previous * previous + beforePrevious * beforePrevious - coefficient * previous * beforePrevious
        return 2.0 * sqrt(power.coerceAtLeast(0.0)) / (end - start)
    }

    private fun rms(samples: FloatArray, from: Int, to: Int): Double {
        var squares = 0.0
        for (i in from until to) squares += samples[i].toDouble() * samples[i]
        return sqrt(squares / (to - from))
    }

    private fun assertLevelClose(expected: Double, actual: Double) {
        val difference = 20.0 * log10(actual / expected)
        assertTrue("电平差 $difference dB", abs(difference) < 1.5)
    }
}
