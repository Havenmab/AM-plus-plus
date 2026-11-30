package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

internal object Loudness {
    private const val OFFSET_LU = -0.691
    private val absoluteGate = powerAt(-70.0)

    fun blockFrames(sampleRate: Int): Int = (0.4 * sampleRate).roundToInt()

    fun lufs(power: Double): Double = if (power > 0.0) OFFSET_LU + 10 * log10(power) else Double.NEGATIVE_INFINITY

    fun powerAt(lufs: Double): Double = 10.0.pow((lufs - OFFSET_LU) / 10.0)

    fun integrated(blockPowers: DoubleArray): Double {
        var absoluteSum = 0.0
        var absoluteCount = 0
        for (power in blockPowers) {
            if (power > absoluteGate) {
                absoluteSum += power
                absoluteCount++
            }
        }
        if (absoluteCount == 0) return Double.NEGATIVE_INFINITY
        // 相对门限是通过绝对门限的平均能量减 10 LU，即该能量的十分之一。
        val gate = maxOf(absoluteGate, absoluteSum / absoluteCount * 0.1)
        var sum = 0.0
        var count = 0
        for (power in blockPowers) {
            if (power > gate) {
                sum += power
                count++
            }
        }
        return lufs(sum / count)
    }
}

/** BS.1770 的 K 加权。按采样率换算标准 48 kHz 滤波器的两级系数。 */
internal class KWeighting(sampleRate: Int) {
    private val shelf: Biquad
    private val highPass: Biquad

    init {
        // 第一级高频搁架，补偿头部衍射造成的频响变化。
        val shelfK = tan(PI * 1681.974450955533 / sampleRate)
        val shelfKOverQ = shelfK / 0.7071752369554196
        val shelfKSquared = shelfK * shelfK
        val highGain = amplitudeGain(3.999843853973347)
        val transitionGain = highGain.pow(0.4996667741545416)
        val shelfA0 = 1.0 + shelfKOverQ + shelfKSquared
        shelf = Biquad(
            (highGain + transitionGain * shelfKOverQ + shelfKSquared) / shelfA0,
            2 * (shelfKSquared - highGain) / shelfA0,
            (highGain - transitionGain * shelfKOverQ + shelfKSquared) / shelfA0,
            2 * (shelfKSquared - 1.0) / shelfA0,
            (1.0 - shelfKOverQ + shelfKSquared) / shelfA0
        )
        // 第二级 RLB 高通，分子沿用标准的 [1, -2, 1]。
        val highPassK = tan(PI * 38.13547087602444 / sampleRate)
        val highPassKOverQ = highPassK / 0.5003270373238773
        val highPassKSquared = highPassK * highPassK
        val highPassA0 = 1.0 + highPassKOverQ + highPassKSquared
        highPass = Biquad(
            1.0, -2.0, 1.0,
            2 * (highPassKSquared - 1.0) / highPassA0,
            (1.0 - highPassKOverQ + highPassKSquared) / highPassA0
        )
    }

    fun power(sample: Double): Double {
        val weighted = highPass.process(shelf.process(sample))
        return weighted * weighted
    }
}

internal fun amplitudeGain(db: Double): Double = 10.0.pow(db / 20.0)

/** 每 400 毫秒测量未回拉的混音，避免增益变化反过来改变检测结果。 */
internal class LoudnessControl(sampleRate: Int, private val referenceLufs: Double) {
    private val blockFrames = Loudness.blockFrames(sampleRate)
    private val smoothing = 1.0 - exp(-1.0 / (0.3 * sampleRate))
    private val leftWeighting = KWeighting(sampleRate)
    private val rightWeighting = KWeighting(sampleRate)
    private var frames = 0
    private var power = 0.0
    private var targetDb = 0.0
    private var gainDb = 0.0

    fun gain(left: Double, right: Double): Double {
        gainDb += smoothing * (targetDb - gainDb)
        power += leftWeighting.power(left) + rightWeighting.power(right)
        if (++frames == blockFrames) {
            val excess = Loudness.lufs(power / frames) - referenceLufs - 1.5
            targetDb = -excess.coerceIn(0.0, 3.0)
            power = 0.0
            frames = 0
        }
        return amplitudeGain(gainDb)
    }
}
