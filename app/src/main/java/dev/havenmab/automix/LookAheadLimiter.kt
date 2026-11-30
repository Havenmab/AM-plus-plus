package dev.havenmab.automix

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.roundToInt

/** 双声道共用增益的前视限幅器。送入静音可取出缓冲中的最后几个采样。 */
internal class LookAheadLimiter(sampleRate: Int) {
    val lookAheadFrames = (0.005 * sampleRate).roundToInt()
    private val window = lookAheadFrames + 1
    private val leftDelay = DoubleArray(window)
    private val rightDelay = DoubleArray(window)
    private val peakFrames = IntArray(window)
    private val peaks = DoubleArray(window)
    private var head = 0
    private var peakCount = 0
    private var inputFrame = 0
    private val release = exp(-1.0 / (0.1 * sampleRate))
    private var releaseGain = 1.0
    private val attackGains = DoubleArray(window) { 1.0 }
    private var gainSum = window.toDouble()

    var leftOut = 0.0
        private set
    var rightOut = 0.0
        private set

    fun push(left: Double, right: Double): Boolean {
        val frame = inputFrame++
        val slot = frame % window
        leftDelay[slot] = left
        rightDelay[slot] = right
        val peak = windowPeak(frame, maxOf(abs(left), abs(right)))
        val target = gainFor(peak)
        releaseGain = minOf(target, target + release * (releaseGain - target))
        gainSum += releaseGain - attackGains[slot]
        attackGains[slot] = releaseGain
        if (frame < lookAheadFrames) return false

        // 平均前视区间的增益，让衰减提前进入。每项增益的峰值窗都包含当前输出采样。
        val gain = (gainSum / window).coerceAtMost(1.0)
        val read = (slot + 1) % window
        leftOut = leftDelay[read] * gain
        rightOut = rightDelay[read] * gain
        return true
    }

    private fun windowPeak(frame: Int, peak: Double): Double {
        // 单调队列保留窗口中可能成为最大值的采样。
        if (peakCount > 0 && peakFrames[head] <= frame - window) {
            head = (head + 1) % window
            peakCount--
        }
        while (peakCount > 0 && peaks[(head + peakCount - 1) % window] <= peak) peakCount--
        val tail = (head + peakCount) % window
        peakFrames[tail] = frame
        peaks[tail] = peak
        peakCount++
        return peaks[head]
    }

    private fun gainFor(peak: Double): Double {
        if (peak <= KNEE_START) return 1.0
        if (peak >= KNEE_END) return CEILING / peak
        val intoKneeDb = 20 * log10(peak / KNEE_START)
        return amplitudeGain(-intoKneeDb * intoKneeDb / (2 * KNEE_DB))
    }

    companion object {
        private const val CEILING = 0.891 // -1 dBFS 向下取整到三位小数。
        private const val KNEE_DB = 2.0
        private val KNEE_START = CEILING * amplitudeGain(-KNEE_DB / 2)
        private val KNEE_END = CEILING * amplitudeGain(KNEE_DB / 2)
    }
}
