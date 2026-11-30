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
    fun preservesAPitchAtBothTempoLimits() {
        val a = mono(FloatArray(rate * 2) { i -> (0.5 * sin(2.0 * PI * 440 * i / rate)).toFloat() })
        val b = mono(FloatArray(rate))
        for (ratio in listOf(0.85, 1.15)) {
            val mix = Mixer.render(
                a, 0.0, b, 0.0, 0.0, 1.0, ratio, MixCurve.EQUAL_POWER, null, 0.0,
                stretchTarget = StretchTarget.A_ONLY
            )
            val cycles = (rate / 4 + 1 until rate * 3 / 4).count { i ->
                mix[i * 2 - 2] <= 0 && mix[i * 2] > 0
            }
            check(abs(cycles * 2.0 - 440) < 4) { "速度 $ratio，主频约 ${cycles * 2} Hz" }
        }
    }

    @Test
    fun keepsBAtOriginalSpeedAndUsesAAlignmentOffset() {
        val a = mono(FloatArray(rate * 2) { if (it < rate / 4) 0.0f else 0.3f })
        val b = mono(FloatArray(rate) { i -> (0.5 * sin(2.0 * PI * 440 * i / rate)).toFloat() })
        val aligned = Mixer.render(a, 0.25, b, 0.0, 0.0, 0.5, 1.0, MixCurve.LINEAR, null, 0.5, alignOffsetSec = -0.125)
        check(aligned[0] == 0.toShort())
        val ratio = 128.0 / 120.0
        val mix = Mixer.render(
            a, 0.25, b, 0.0, 0.0, 0.5, ratio, MixCurve.LINEAR, null, 0.5,
            stretchTarget = StretchTarget.A_ONLY, alignOffsetSec = -0.125
        )
        for (frame in rate / 2 until rate) {
            check(mix[frame * 2] == (b.samples[frame] * 32767).toInt().toShort())
        }
    }

    @Test
    fun cutsDirectlyWhenTheVocalMarginLeavesNoFade() {
        val a = mono(FloatArray(rate) { 0.25f })
        val b = mono(FloatArray(rate) { 0.5f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.1, 0.0, 1.0, MixCurve.LINEAR, null, 0.1)
        check(mix[0] == (0.25f * 32767).toInt().toShort())
        check(mix[rate / 10 * 2] == (0.5f * 32767).toInt().toShort())
    }

    private fun mono(samples: FloatArray): AudioDecoder.Pcm = AudioDecoder.Pcm(samples, rate, 1)
}
