package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt

enum class TransitionType {
    CROSSFADE, BASS_SWAP, BRIDGE, FILTER_SWEEP, ECHO_OUT, HARD_CUT, NO_MIX;

    internal val sequential: Boolean
        get() = this == ECHO_OUT || this == HARD_CUT || this == NO_MIX
}

data class TransitionTypeParams(
    val filterLowHz: Double = 300.0,
    val filterHighHz: Double = 20_000.0,
    val echoBeatSec: Double = 0.5,
    val echoDelayBeats: Int = 1,
    val echoFeedback: Double = 0.5,
    val cutFadeMs: Double = 2.0
) {
    init {
        require(filterLowHz in 20.0..filterHighHz && filterHighHz < Mixer.SR / 2.0)
        require(echoBeatSec.isFinite() && echoBeatSec in 0.01..4.0 && echoDelayBeats in 1..8)
        require(echoFeedback in 0.01..0.85 && cutFadeMs in 0.1..20.0)
    }

    internal val echoBeatFrames: Int get() = (echoBeatSec * Mixer.SR).roundToInt()
    internal val echoDelayFrames: Int get() = echoBeatFrames * echoDelayBeats
    // 第一声回声已带反馈增益，最后一声的峰值低于原始信号的 1%。
    internal val echoRepeats: Int get() = (ln(0.01) / ln(echoFeedback)).toInt() + 1
    internal val echoTailFrames: Int get() = echoDelayFrames * echoRepeats
}

internal object TransitionScorer {
    private const val EPSILON = 1e-9
    private const val BASS_THRESHOLD = 0.42
    private const val UNSTABLE_GRID = 0.08

    data class Features(
        val tempoDifference: Double,
        val camelotDistance: Int?,
        val vocalsConflict: Boolean,
        val bassRatio: Double,
        val introSec: Double,
        val beatSec: Double,
        val barSec: Double,
        val beatResidual: Double? = null,
        val preferBridge: Boolean = tempoDifference > 0.08 + EPSILON
    )

    data class Selection(val type: TransitionType, val reason: String)

    fun select(features: Features, manualType: TransitionType? = null): Selection {
        if (manualType != null) return Selection(manualType, "手动选择 ${manualType.name}")
        val f = features
        val distance = f.camelotDistance
        val (type, detail) = when {
            f.introSec + EPSILON < f.beatSec -> TransitionType.HARD_CUT to "B 可用前奏不足一拍"
            f.introSec + EPSILON < f.barSec -> TransitionType.ECHO_OUT to "B 可用前奏不足一小节"
            distance != null && distance <= 1 && !f.preferBridge && f.tempoDifference <= 0.085 + EPSILON &&
                !f.vocalsConflict -> if (f.bassRatio >= BASS_THRESHOLD) {
                TransitionType.BASS_SWAP to "调性相邻、人声可避，低频占比较高"
            } else {
                TransitionType.CROSSFADE to "调性相邻、人声可避"
            }
            f.preferBridge && f.tempoDifference <= 0.25 + EPSILON -> if ((f.beatResidual ?: 0.0) > UNSTABLE_GRID) {
                TransitionType.ECHO_OUT to "B 拍网残差超过 8%"
            } else {
                TransitionType.BRIDGE to "B 拍网适合原速桥接"
            }
            f.tempoDifference > 0.25 + EPSILON || (distance != null && distance >= 4) ->
                TransitionType.FILTER_SWEEP to "速度差或 Camelot 距离过大"
            distance != null && distance in 2..3 -> TransitionType.BASS_SWAP to "调性有距离，短混并交接低频"
            f.vocalsConflict -> TransitionType.CROSSFADE to "人声可用空间有限，沿用短混位置"
            else -> TransitionType.CROSSFADE to "沿用已测得的有声混合区间"
        }
        val tempo = String.format(Locale.ROOT, "%.1f%%", f.tempoDifference * 100)
        val key = distance?.let { "，Camelot 距离 $it" }.orEmpty()
        return Selection(type, "速度差 $tempo$key，$detail -> ${type.name}")
    }

    fun beatResidual(beats: List<Double>, beatSec: Double): Double? {
        val intervals = beats.zipWithNext { first, second -> second - first }
        if (intervals.size < 4) return null
        // 漏拍相当于整数倍拍长，残差只记录偏离拍网格的部分。
        val errors = intervals.map { interval ->
            val beatsBetween = interval / beatSec
            abs(beatsBetween - round(beatsBetween).coerceAtLeast(1.0))
        }
        return errors.sorted()[errors.size * 3 / 4]
    }
}
