package dev.havenmab.automix

import org.junit.Test

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class StructureAnalysisTest {
    @Test
    fun findsRecurringChorusesAndInstrumentalEdgesFromPcm() {
        val opening = listOf(391.995 to 0.045, 493.883 to 0.025, 587.330 to 0.020)
        val verse = listOf(369.994 to 0.120, 466.164 to 0.050, 554.365 to 0.035)
        val chorus = listOf(261.626 to 0.220, 329.628 to 0.120, 440.000 to 0.090)
        val outro = listOf(311.127 to 0.045, 415.305 to 0.025, 349.228 to 0.020)
        val pcm = tone(8, opening) + tone(8, verse) + tone(8, chorus) +
            tone(8, verse) + tone(8, chorus) + tone(8, outro)
        val chunks = listOf(0.08, 0.64, 0.85, 0.64, 0.85, 0.08).mapIndexed { index, score ->
            VocalModel.Chunk(index * 8.0, (index + 1) * 8.0, score)
        }
        val result = analyzePcm(pcm, chunks)

        check(result.sections.map { it.endSec } == listOf(8.0, 16.0, 24.0, 32.0, 40.0, 48.0)) { result }
        check(result.sections.map { it.label } == listOf(
            StructureAnalysis.Label.INTRO, StructureAnalysis.Label.VERSE, StructureAnalysis.Label.CHORUS,
            StructureAnalysis.Label.VERSE, StructureAnalysis.Label.CHORUS, StructureAnalysis.Label.OUTRO
        )) { result }
        check(result.introEndSec == 8.0 && result.outroStartSec == 40.0 && result.firstDropSec == null) { result }
        check(result.mixInCandidates == listOf(0.0, 2.0, 4.0, 6.0)) { result }
        check(result.mixOutCandidates == listOf(40.0, 42.0, 44.0)) { result }
    }

    @Test
    fun detectsTimbreChangesAtTheSamePitchClass() {
        val pcm = tone(8, listOf(130.813 to 0.06)) + tone(12, listOf(1046.504 to 0.18))
        val result = analyzePcm(pcm, listOf(VocalModel.Chunk(0.0, 20.0, 0.05)))

        check(result.sections.first().label == StructureAnalysis.Label.INTRO) { result }
        check(result.introEndSec == 8.0 && result.sections[1].startSec == 8.0) { result }
    }

    @Test
    fun sustainedVocalSuppliesAnIntroDeadlineWithoutASpectralChange() {
        val pcm = tone(12, listOf(261.626 to 0.07, 329.628 to 0.04))
        val result = analyzePcm(pcm, listOf(VocalModel.Chunk(0.0, 4.0, 0.08), VocalModel.Chunk(4.0, 12.0, 0.80)))

        check(result.sections == listOf(
            StructureAnalysis.Section(0.0, 4.0, StructureAnalysis.Label.INTRO),
            StructureAnalysis.Section(4.0, 12.0, StructureAnalysis.Label.VERSE)
        )) { result }
        check(result.introEndSec == 4.0 && result.mixInCandidates == listOf(0.0, 2.0)) { result }
        check(result.outroStartSec == null && result.mixOutCandidates.isEmpty()) { result }
    }

    @Test
    fun dropSnapsToTheBarAndKeepsTheEarlierArrangementChangeVisible() {
        val result = synthetic(
            listOf(Style(6.0, 0.04), Style(14.5, 0.08), Style(22.0, 0.28, bass = 0.75))
        )

        check(result.sections.map { it.startSec } == listOf(0.0, 6.0, 14.0)) { result }
        check(result.sections.last().label == StructureAnalysis.Label.DROP) { result }
        check(result.firstDropSec == 14.0 && result.introEndSec == 14.0) { result }
        check(result.mixInCandidates.last() == 12.0 && result.mixOutCandidates.isEmpty()) { result }
    }

    @Test
    fun clippedEdgesKeepMediaTimestampsAndDoNotImplyIntroOrOutro() {
        val result = synthetic(
            listOf(Style(8.0, 0.04), Style(16.0, 0.16, vocal = 0.70), Style(24.0, 0.06)),
            from = 2.25, to = 21.25
        )

        check(result.sections.map { it.startSec } == listOf(2.25, 8.0, 16.0) && result.sections.last().endSec == 21.25) { result }
        check(result.sections.map { it.label } == listOf(
            StructureAnalysis.Label.UNKNOWN, StructureAnalysis.Label.VERSE, StructureAnalysis.Label.UNKNOWN
        )) { result }
        check(result.introEndSec == null && result.outroStartSec == null) { result }
        check(result.mixInCandidates.isEmpty() && result.mixOutCandidates.isEmpty()) { result }
    }

    @Test
    fun stableAudioAndSilenceHaveNoStructureCues() {
        check(synthetic(listOf(Style(20.0, 0.08))) == StructureAnalysis.Result())
        val silence = FloatArray(8 * MixFeatures.SAMPLE_RATE)
        check(analyzePcm(silence, listOf(VocalModel.Chunk(0.0, 8.0, 0.0))) == StructureAnalysis.Result())
    }

    private data class Style(val endSec: Double, val rms: Double, val vocal: Double = 0.05, val bass: Double = 0.03)

    private fun synthetic(styles: List<Style>, from: Double = 0.0, to: Double = styles.last().endSec): StructureAnalysis.Result {
        val duration = styles.last().endSec
        val beats = beats(duration)
        val downbeats = downbeats(duration)
        val frames = beats.asIterable().mapNotNull { beat ->
            val time = beat + 0.25
            if (time < from || time >= to) return@mapNotNull null
            val index = styles.indexOfFirst { time < it.endSec }
            MixFeatures.StructureFrame(time, DoubleArray(12) { if (it == index) 1.0 else 0.0 }, DoubleArray(13))
        }
        val bars = (listOf(from) + MixFeatures.barStarts(beats, downbeats, duration).filter { it > from && it < to } + to)
            .zipWithNext { start, end ->
                val style = styles.first { (start + end) * 0.5 < it.endSec }
                MixFeatures.Bar(start, end, style.rms, 0.01, style.vocal, style.bass)
            }
        val analysis = MixFeatures.Analysis(emptyList(), null, MixFeatures.LoudnessAnalysis(-20.0, emptyList()), frames)
        return StructureAnalysis.analyze(analysis, beats, downbeats, bars, from, to, duration)
    }

    private fun analyzePcm(pcm: FloatArray, chunks: List<VocalModel.Chunk>): StructureAnalysis.Result {
        val range = MixFeatures.analysisWindow(pcm.size, tail = false)
        val duration = range.endSec
        val beats = beats(duration)
        val downbeats = downbeats(duration)
        val features = MixFeatures.analyzeWindow(pcm, 1, range, chunks, collectStructure = true)
        val bars = MixFeatures.aggregateBars(features.frames, beats, downbeats, duration, modelChunks = chunks)
        return StructureAnalysis.analyze(features, beats, downbeats, bars, 0.0, duration, duration)
    }

    private fun beats(duration: Double) = FloatArray((duration * 2).roundToInt()) { it * 0.5f }

    private fun downbeats(duration: Double) = FloatArray((duration * 0.5).roundToInt()) { it * 2.0f }

    private fun tone(seconds: Int, frequencies: List<Pair<Double, Double>>): FloatArray {
        val rate = MixFeatures.SAMPLE_RATE
        return FloatArray(seconds * rate) { sample ->
            frequencies.sumOf { (hz, amplitude) -> amplitude * sin(2.0 * PI * hz * sample / rate) }.toFloat()
        }
    }
}
