package dev.havenmab.automix.eval

import dev.havenmab.automix.MixFeatures
import dev.havenmab.automix.MixPlan
import dev.havenmab.automix.StretchTarget
import dev.havenmab.automix.TransitionMode
import dev.havenmab.automix.eval.SyntheticFixtures.RATE
import dev.havenmab.automix.eval.SyntheticFixtures.TimeSpan
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object MixMetrics {
    private const val PCM_SCALE = 32768.0
    private const val CHANNELS = 2
    private const val ALIGN_COUNT = 3
    private const val ALIGN_SEARCH_SEC = 0.040
    private const val MIN_CLICK_AMPLITUDE = 0.014

    fun findGaps(pcm: ShortArray, minMs: Double = 10.0): List<TimeSpan> = buildList {
        val minFrames = ceil(minMs * RATE / 1000).toInt().coerceAtLeast(1)
        val frames = pcm.size / CHANNELS
        var start = -1
        for (frame in 0..frames) {
            val silent = frame < frames && pcm[2 * frame].toInt() == 0 && pcm[2 * frame + 1].toInt() == 0
            if (silent) {
                if (start < 0) start = frame
            } else if (start >= 0) {
                if (frame - start >= minFrames) add(TimeSpan(start.toDouble() / RATE, frame.toDouble() / RATE))
                start = -1
            }
        }
    }

    fun findJumps(pcm: ShortArray, threshold: Double = 0.5): List<Double> = buildList {
        val limit = threshold * PCM_SCALE
        for (frame in 1 until pcm.size / CHANNELS) {
            val i = 2 * frame
            if (abs(pcm[i] - pcm[i - 2]) > limit || abs(pcm[i + 1] - pcm[i - 1]) > limit) add(frame.toDouble() / RATE)
        }
    }

    fun peak(pcm: ShortArray): Double = (pcm.maxOfOrNull { abs(it.toInt()) } ?: 0) / PCM_SCALE

    fun shortTermLufs(pcm: ShortArray, fromSec: Double): Double {
        val start = (fromSec * RATE).roundToInt()
        val frames = (0.4 * RATE).roundToInt()
        require(start >= 0 && start + frames <= pcm.size / CHANNELS)
        val samples = FloatArray(CHANNELS * frames) { i -> (pcm[CHANNELS * start + i] / PCM_SCALE).toFloat() }
        return MixFeatures.loudness(samples, CHANNELS, RATE).shortTerm.single().lufs
    }

    // 两轨的合成标记分别放在左、右声道。真值只用于限定搜索窗，读数来自 PCM 的峰值位置。
    fun alignError(rendered: ShortArray, aDownbeats: FloatArray, bDownbeats: FloatArray, plan: MixPlan): List<Double?> {
        if (plan.transitionType.sequential) return List(ALIGN_COUNT) { null }
        val speed = speedA(plan)
        val leadFrames = (minOf(2.0, plan.transitionStartSec / speed) * RATE).toInt()
        fun projected(times: FloatArray, start: Double, rate: Double, stride: Int, phase: Int = 0): List<Double> = times
            .map { (it.toDouble() - start) / rate }
            .filter { it in 0.0..<plan.transitionDurationSec }
            .sorted().filterIndexed { index, _ -> index % stride == phase }.take(ALIGN_COUNT)
        val a = projected(aDownbeats, plan.transitionStartSec, speed, plan.aDownbeatStride, plan.aDownbeatPhase)
        val b = projected(bDownbeats, plan.bSourceStartSec, 1.0, plan.bDownbeatStride)
        val radius = (ALIGN_SEARCH_SEC * RATE).roundToInt()
        fun peakAt(delay: Double?, channel: Int): Int? {
            if (delay == null) return null
            val expected = leadFrames + (delay * RATE).roundToInt()
            val from = maxOf(leadFrames, expected - radius)
            val to = minOf(rendered.size / CHANNELS - 1, expected + radius)
            var maxSample = (MIN_CLICK_AMPLITUDE * PCM_SCALE).toInt()
            var best: Int? = null
            for (frame in from..to) {
                val sample = abs(rendered[CHANNELS * frame + channel].toInt())
                if (sample > maxSample) {
                    maxSample = sample
                    best = frame
                }
            }
            return best
        }
        return List(ALIGN_COUNT) { index ->
            val left = peakAt(a.getOrNull(index), 0)
            val right = peakAt(b.getOrNull(index), 1)
            if (left != null && right != null) (left - right) * 1000.0 / RATE else null
        }
    }

    fun vocalOverlapSeconds(aSpans: List<TimeSpan>, bSpans: List<TimeSpan>, plan: MixPlan): Double {
        if (plan.transitionType.sequential) return 0.0
        fun onOutput(spans: List<TimeSpan>, start: Double, speed: Double): List<TimeSpan> {
            val clipped = spans.mapNotNull { span ->
                val from = maxOf(0.0, (span.startSec - start) / speed)
                val to = minOf(plan.transitionDurationSec, (span.endSec - start) / speed)
                if (from < to) TimeSpan(from, to) else null
            }.sortedBy { it.startSec }
            return buildList {
                for (span in clipped) {
                    val previous = lastOrNull()
                    if (previous != null && span.startSec <= previous.endSec) {
                        this[lastIndex] = TimeSpan(previous.startSec, maxOf(span.endSec, previous.endSec))
                    } else add(span)
                }
            }
        }
        val a = onOutput(aSpans, plan.transitionStartSec, speedA(plan))
        val b = onOutput(bSpans, plan.bSourceStartSec, 1.0)
        return a.sumOf { left ->
            b.sumOf { right -> (minOf(left.endSec, right.endSec) - maxOf(left.startSec, right.startSec)).coerceAtLeast(0.0) }
        }
    }

    private fun speedA(plan: MixPlan): Double =
        if (plan.transitionMode == TransitionMode.STRETCH && plan.stretchTarget == StretchTarget.A_ONLY) plan.tempoRatio else 1.0
}
