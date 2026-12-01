package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.tan

/** 四阶 Linkwitz–Riley 分频，每个声道使用独立状态。 */
internal class Lr4Crossover(sampleRate: Int, cutoffHz: Double = 120.0) {
    // 双线性变换预扭曲截止频率，每个分支级联两个二阶 Butterworth。
    private val k = tan(PI * cutoffHz / sampleRate)
    private val kOverQ = k * sqrt(2.0)
    private val norm = 1.0 / (1.0 + kOverQ + k * k)
    private val a1 = 2.0 * (k * k - 1.0) * norm
    private val a2 = (1.0 - kOverQ + k * k) * norm
    private val lowGain = k * k * norm
    private val lowFirst = Biquad(lowGain, 2 * lowGain, lowGain, a1, a2)
    private val lowSecond = Biquad(lowGain, 2 * lowGain, lowGain, a1, a2)
    private val highFirst = Biquad(norm, -2 * norm, norm, a1, a2)
    private val highSecond = Biquad(norm, -2 * norm, norm, a1, a2)

    var low = 0.0
        private set
    var high = 0.0
        private set

    fun process(sample: Double) {
        low = lowSecond.process(lowFirst.process(sample))
        high = highSecond.process(highFirst.process(sample))
    }

    // LR4 两路相加等价于这个二阶全通，用于补偿另一支路的相位。
    fun allPass() = Biquad(a2, a1, 1.0, a1, a2)
}

internal class Lr4ThreeBand(sampleRate: Int) {
    private val lower = Lr4Crossover(sampleRate, MixFeatures.LOW_CROSSOVER_HZ)
    private val upper = Lr4Crossover(sampleRate, MixFeatures.HIGH_CROSSOVER_HZ)
    private val compensateLow = upper.allPass()

    var low = 0.0
        private set
    val mid: Double get() = upper.low
    val high: Double get() = upper.high

    fun process(sample: Double) {
        lower.process(sample)
        upper.process(lower.high)
        low = compensateLow.process(lower.low)
    }
}
