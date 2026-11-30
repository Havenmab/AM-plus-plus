package dev.havenmab.automix

import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class MixerTest {
    private val rate = Mixer.SR

    @Test
    fun mixesTheFirstIntroSamplesDuringTheFade() {
        val a = mono(FloatArray(rate))
        val b = mono(FloatArray(rate) { if (it < rate / 5) 0.4f else 0.1f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.1, 0.4, 1.0, MixCurve.LINEAR, null, 0.1)
        check(mix[rate / 20 * 2] == 0.toShort())
        check(abs(mix[rate / 5 * 2] - (32767 * 0.1)) < 2)
        check(abs(mix[rate / 2 * 2] - (32767 * 0.1)) < 2)
    }

    @Test
    fun readsFromThePlannedSourceTimeWithinADecodeWindow() {
        val a = mono(FloatArray(rate))
        val b = mono(FloatArray(rate) { if (it < rate / 4) 0.0f else 0.3f })
        val mix = Mixer.render(
            a, 0.0, b, 2.25, 0.0, 0.4, 1.0, MixCurve.LINEAR, null, 0.1,
            bPcmStartSec = 2.0
        )
        check(abs(mix[rate / 10 * 2] - (32767 * 0.075)) < 2)
    }

    @Test
    fun preservesPitchAtBothTempoLimits() {
        val a = mono(FloatArray(rate))
        val b = mono(FloatArray(rate * 2) { i -> (0.5 * sin(2.0 * PI * 440 * i / rate)).toFloat() })
        for (ratio in listOf(0.85, 1.15)) {
            val mix = Mixer.render(a, 0.0, b, 0.0, 0.0, 0.5, ratio, MixCurve.EQUAL_POWER, null, 0.5)
            val cycles = (rate / 2 + 1 until rate).count { i ->
                mix[i * 2 - 2] <= 0 && mix[i * 2] > 0
            }
            check(abs(cycles * 2.0 - 440) < 4) { "速度 $ratio，主频约 ${cycles * 2} Hz" }
        }
    }

    private fun mono(samples: FloatArray): AudioDecoder.Pcm = AudioDecoder.Pcm(samples, rate, 1)
}
