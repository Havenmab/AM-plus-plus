package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.tan

internal class FilterSweep(private val params: TransitionTypeParams) {
    private val low = Array(2) { SweepFilter() }
    private val high = Array(2) { SweepFilter() }
    private val range = ln(params.filterHighHz / params.filterLowHz)
    private var coefficient = 0.0
    private var aWet = 0.0
    private var bWet = 0.0

    fun progress(t: Double) {
        // B 的高通截止频率向下扫，逐步放开低频并在末端恢复全频。
        coefficient = tan(PI * params.filterHighHz * exp(-range * t) / Mixer.SR)
        aWet = (t * 8).coerceAtMost(1.0)
        bWet = ((1.0 - t) * 8).coerceAtMost(1.0)
    }

    fun mix(channel: Int, a: Float, b: Double, gainA: Double, gainB: Double): Double {
        val aLow = low[channel].process(a.toDouble(), coefficient, highPass = false)
        val bHigh = high[channel].process(b, coefficient, highPass = true)
        return (a * (1.0 - aWet) + aLow * aWet) * gainA + (b * (1.0 - bWet) + bHigh * bWet) * gainB
    }

    // 保留积分器状态，更新截止频率时无需重建滤波器。
    private class SweepFilter {
        private var state1 = 0.0
        private var state2 = 0.0

        fun process(sample: Double, g: Double, highPass: Boolean): Double {
            val a1 = 1.0 / (1.0 + g * (g + 1.4142135623730951))
            val a2 = g * a1
            val a3 = g * a2
            val v3 = sample - state2
            val v1 = a1 * state1 + a2 * v3
            val v2 = state2 + a2 * state1 + a3 * v3
            state1 = 2.0 * v1 - state1
            state2 = 2.0 * v2 - state2
            return if (highPass) sample - 1.4142135623730951 * v1 - v2 else v2
        }
    }
}

internal class EchoTail(private val params: TransitionTypeParams) {
    private val captureFrames = params.echoBeatFrames
    private val delayFrames = params.echoDelayFrames
    val tailFrames = params.echoTailFrames
    private val leftDelay = DoubleArray(delayFrames)
    private val rightDelay = DoubleArray(delayFrames)
    private var position = 0
    var left = 0.0
        private set
    var right = 0.0
        private set

    fun process(frame: Int, aLeft: Float, aRight: Float, ramp: Int) {
        if (frame < -delayFrames || frame >= tailFrames) {
            left = 0.0
            right = 0.0
            return
        }
        val capture = if (frame < 0) {
            (minOf(frame + captureFrames, -frame - 1).toDouble() / ramp).coerceIn(0.0, 1.0)
        } else 0.0
        val decay = ((tailFrames - frame - 1).toDouble() / ramp).coerceIn(0.0, 1.0)
        left = leftDelay[position] * decay
        right = rightDelay[position] * decay
        leftDelay[position] = leftDelay[position] * params.echoFeedback + aLeft * capture * params.echoFeedback
        rightDelay[position] = rightDelay[position] * params.echoFeedback + aRight * capture * params.echoFeedback
        if (++position == delayFrames) position = 0
    }
}
