package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal fun buildCrossfadeCurves(crossover: Double, held: Double): CrossfadeCurves =
    CrossfadeCurves(crossover.coerceIn(0.15, 0.85), held.coerceIn(0.0, 0.8))

internal class CrossfadeCurves(val crossover: Double, held: Double) {
    val lead = crossover * (1.0 - held)
    val trail = crossover + (1.0 - crossover) * held
    var a = 1.0
        private set
    var b = 0.0
        private set

    fun progress(t: Double) {
        when {
            t <= 0.0 -> {
                a = 1.0
                b = 0.0
            }
            t >= 1.0 -> {
                a = 0.0
                b = 1.0
            }
            t in lead..trail -> {
                a = TOGETHER_GAIN
                b = TOGETHER_GAIN
            }
            else -> {
                val angle = if (t < lead) {
                    PI / 4.0 * (t / lead)
                } else {
                    // 从平台平滑退出，让末尾重拍保留足够的瞬态。
                    val release = (t - trail) / (1.0 - trail)
                    PI / 4.0 * (1.0 + release * release)
                }
                a = cos(angle)
                b = sin(angle)
            }
        }
    }

    fun headroom(t: Double): Double {
        // 两侧以交接点为中心，端点增益及其一阶导数连续。
        val side = if (t <= crossover) t / crossover else (1.0 - t) / (1.0 - crossover)
        val bell = sin(PI / 2.0 * side)
        return amplitudeGain(-1.5 * bell * bell)
    }

    private companion object {
        const val TOGETHER_GAIN = 0.7071067811865476
    }
}
