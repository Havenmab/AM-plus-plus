package dev.havenmab.automix

import org.junit.Test

class BeatModelTest {
    @Test
    fun usesOnlyMelFramesWhoseCentersAreInsideTheAudio() {
        val block = 30 * MixFeatures.SAMPLE_RATE
        val hop = MixFeatures.SAMPLE_RATE / 50
        check(BeatModel.logmelFrameCount(block) == 1500)
        check(BeatModel.logmelFrameCount(5 * block + hop) == 7501)
        check(BeatModel.logmelFrameCount(5 * block + hop + 1) == 7502)
        check(BeatModel.logmelFrameCount(0) == 0)
    }
}
