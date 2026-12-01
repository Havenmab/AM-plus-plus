package dev.havenmab.automix

import kotlin.math.abs

enum class HarmonicOverlap { FULL, BASS_HANDOFF, FILTERED }

internal enum class KeyRelation(val lengthFactor: Double) {
    COMPATIBLE(1.0), ADJACENT(0.85), NEUTRAL(0.7), CLASHING(0.4), UNKNOWN(1.0)
}

internal data class HarmonicPolicy(
    val distance: Int?,
    val overlap: HarmonicOverlap,
    val relation: KeyRelation
) {
    companion object {
        fun between(a: MixFeatures.Key?, b: MixFeatures.Key?): HarmonicPolicy {
            if (a == null || b == null) return HarmonicPolicy(null, HarmonicOverlap.FULL, KeyRelation.UNKNOWN)

            val difference = abs(wheelPosition(a) - wheelPosition(b))
            val numberSteps = minOf(difference, 12 - difference)
            val modeSteps = if (a.isMajor == b.isMajor) 0 else 1
            val distance = numberSteps + modeSteps
            return when (distance) {
                0 -> HarmonicPolicy(distance, HarmonicOverlap.FULL, KeyRelation.COMPATIBLE)
                1 -> HarmonicPolicy(distance, HarmonicOverlap.FULL, KeyRelation.ADJACENT)
                2, 3 -> HarmonicPolicy(distance, HarmonicOverlap.BASS_HANDOFF, KeyRelation.NEUTRAL)
                else -> HarmonicPolicy(distance, HarmonicOverlap.FILTERED, KeyRelation.CLASHING)
            }
        }

        private fun wheelPosition(key: MixFeatures.Key): Int {
            // 关系大小调共用编号，A/B 轨道间另计一步。
            val relativeMajorRoot = key.root + if (key.isMajor) 0 else 3
            return (relativeMajorRoot * 7) % 12
        }
    }
}
