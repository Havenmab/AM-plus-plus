package dev.havenmab.automix

import org.junit.Test

class HarmonicOverlapTest {
    @Test
    fun countsCamelotStepsAcrossNumbersModesAndTheWraparound() {
        val cMajor = MixFeatures.Key(0, true)
        val aMinor = MixFeatures.Key(9, false)
        val eMajor = MixFeatures.Key(4, true) // 12B
        val bMajor = MixFeatures.Key(11, true) // 1B
        val gSharpMinor = MixFeatures.Key(8, false) // 1A

        check(HarmonicPolicy.between(cMajor, cMajor).distance == 0)
        check(HarmonicPolicy.between(cMajor, aMinor).distance == 1)
        check(HarmonicPolicy.between(eMajor, bMajor).distance == 1)
        check(HarmonicPolicy.between(bMajor, eMajor).distance == 1)
        check(HarmonicPolicy.between(eMajor, gSharpMinor).distance == 2)
        check(HarmonicPolicy.between(cMajor, MixFeatures.Key(3, false)).distance == 7)
    }

    @Test
    fun choosesOverlapAndLengthAtEachDistanceBoundary() {
        val cMajor = MixFeatures.Key(0, true)
        val gMajor = MixFeatures.Key(7, true)
        val dMajor = MixFeatures.Key(2, true)
        val aMajor = MixFeatures.Key(9, true)
        val cMinor = MixFeatures.Key(0, false)

        check(HarmonicPolicy.between(cMajor, gMajor) == HarmonicPolicy(1, HarmonicOverlap.FULL, KeyRelation.ADJACENT))
        check(HarmonicPolicy.between(cMajor, dMajor) == HarmonicPolicy(2, HarmonicOverlap.BASS_HANDOFF, KeyRelation.NEUTRAL))
        check(HarmonicPolicy.between(cMajor, aMajor) == HarmonicPolicy(3, HarmonicOverlap.BASS_HANDOFF, KeyRelation.NEUTRAL))
        check(HarmonicPolicy.between(cMajor, cMinor) == HarmonicPolicy(4, HarmonicOverlap.FILTERED, KeyRelation.CLASHING))
    }

    @Test
    fun keepsEitherUnknownKeyNeutral() {
        val cMajor = MixFeatures.Key(0, true)
        val neutral = HarmonicPolicy(null, HarmonicOverlap.FULL, KeyRelation.UNKNOWN)
        check(HarmonicPolicy.between(null, cMajor) == neutral)
        check(HarmonicPolicy.between(cMajor, null) == neutral)
    }
}
