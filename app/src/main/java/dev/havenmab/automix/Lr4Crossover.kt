package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.tan

/** 120 Hz 四阶 Linkwitz–Riley 分频，每个声道使用独立状态。 */
internal class Lr4Crossover(sampleRate: Int) {
    // 双线性变换预扭曲截止频率，每个分支级联两个二阶 Butterworth。
    private val k = tan(PI * 120.0 / sampleRate)
    private val kOverQ = k * sqrt(2.0)
    private val norm = 1.0 / (1.0 + kOverQ + k * k)
    private val a1 = 2.0 * (k * k - 1.0) * norm
    private val a2 = (1.0 - kOverQ + k * k) * norm
    private val lowFirst = Biquad(k * k * norm, 2.0, a1, a2)
    private val lowSecond = Biquad(k * k * norm, 2.0, a1, a2)
    private val highFirst = Biquad(norm, -2.0, a1, a2)
    private val highSecond = Biquad(norm, -2.0, a1, a2)

    var low = 0.0
        private set
    var high = 0.0
        private set

    fun process(sample: Double) {
        low = lowSecond.process(lowFirst.process(sample))
        high = highSecond.process(highFirst.process(sample))
    }

    private class Biquad(
        private val b0: Double, middle: Double, private val a1: Double, private val a2: Double
    ) {
        private val b1 = middle * b0
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(sample: Double): Double {
            val output = b0 * sample + z1
            z1 = b1 * sample - a1 * output + z2
            z2 = b0 * sample - a2 * output
            return output
        }
    }
}
