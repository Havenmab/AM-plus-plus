package dev.havenmab.automix

import org.junit.Test

class AnalysisTimingTest {
    @Test
    fun reportsNonnegativeTimingsForAllAnalysisStages() {
        val timing = AnalysisTiming()
        for (stage in AnalysisTiming.Stage.entries) check(timing.measure(stage) { stage.name } == stage.name)
        val result = timing.result()
        val stages = listOf(result.decodeMs, result.beatsMs, result.featuresMs, result.vocalMs)
        check(stages.all { it >= 0 } && result.totalMs >= stages.sum())
        check(Regex("analysis: decode=\\d+ms beats=\\d+ms features=\\d+ms vocal=\\d+ms total=\\d+ms").matches(result.statusLine()))
    }
}
