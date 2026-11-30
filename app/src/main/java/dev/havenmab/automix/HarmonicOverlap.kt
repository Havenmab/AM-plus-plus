package dev.havenmab.automix

import kotlin.math.abs

enum class HarmonicOverlap { FULL, BASS_HANDOFF, FILTERED }

internal data class HarmonicPolicy(
    val distance: Int?,
    val overlap: HarmonicOverlap,
    val maxBars: Int,
    val requiresBassHandoff: Boolean
) {
    companion object {
        fun between(a: MixFeatures.Key?, b: MixFeatures.Key?): HarmonicPolicy {
            if (a == null || b == null) return HarmonicPolicy(null, HarmonicOverlap.FULL, 16, false)

            val difference = abs(wheelPosition(a) - wheelPosition(b))
            val numberSteps = minOf(difference, 12 - difference)
            val modeSteps = if (a.isMajor == b.isMajor) 0 else 1
            val distance = numberSteps + modeSteps
            return when (distance) {
                0, 1 -> HarmonicPolicy(distance, HarmonicOverlap.FULL, 32, false)
                2, 3 -> HarmonicPolicy(distance, HarmonicOverlap.BASS_HANDOFF, 8, true)
                else -> HarmonicPolicy(distance, HarmonicOverlap.FILTERED, 4, false)
            }
        }

        private fun wheelPosition(key: MixFeatures.Key): Int {
            // 关系大小调共用编号，A/B 轨道间另计一步。
            val relativeMajorRoot = key.root + if (key.isMajor) 0 else 3
            return (relativeMajorRoot * 7) % 12
        }
    }
}
