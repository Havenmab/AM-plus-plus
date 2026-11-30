package dev.havenmab.automix

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

object StructureAnalysis {
    private const val VOCAL_THRESHOLD = 0.55
    private const val AUDIBLE_RMS = 0.0056234132519 // -45 dBFS
    private const val EDGE_TOLERANCE_SEC = 1.0 / MixFeatures.SAMPLE_RATE
    private const val MIN_NOVELTY = 0.12

    enum class Label { INTRO, VERSE, CHORUS, OUTRO, DROP, UNKNOWN }

    data class Section(val startSec: Double, val endSec: Double, val label: Label)

    data class Result(
        val sections: List<Section> = emptyList(),
        val introEndSec: Double? = null,
        val outroStartSec: Double? = null,
        val mixInCandidates: List<Double> = emptyList(),
        val mixOutCandidates: List<Double> = emptyList(),
        val firstDropSec: Double? = null
    )

    private data class BeatFeature(val chroma: DoubleArray, val mfcc: DoubleArray, val hasChroma: Boolean)
    private data class Span(val start: Double, val end: Double)
    private data class Profile(val rms: Double, val vocalScore: Double, val bassRatio: Double, val flux: Double)

    fun analyze(
        analysis: MixFeatures.Analysis,
        beats: FloatArray,
        downbeats: FloatArray,
        bars: List<MixFeatures.Bar>,
        analyzedFromSec: Double,
        analyzedToSec: Double,
        durationSec: Double
    ): Result {
        if (analysis.structureFrames.isEmpty() || !durationSec.isFinite() || durationSec <= 0.0 ||
            !analyzedFromSec.isFinite() || !analyzedToSec.isFinite()) return Result()
        val from = analyzedFromSec.coerceAtLeast(0.0)
        val to = analyzedToSec.coerceAtMost(durationSec)
        if (from >= to) return Result()
        val windowBars = bars.filter { it.startSec >= from && it.endSec <= to }

        val barStarts = MixFeatures.barStarts(beats, downbeats, durationSec).filter { it >= from && it < to }
        if (barStarts.size < 2) return Result()
        val barSeconds = median(barStarts.zipWithNext { a, b -> b - a })
        val grid = MixFeatures.timingPoints(beats, durationSec).filter { it >= from && it < to }
        val beatSeconds = if (grid.size > 1) median(grid.zipWithNext { a, b -> b - a }) else barSeconds / 4.0
        val beatsPerBar = (barSeconds / beatSeconds).roundToInt().coerceIn(2, 8)
        val endBeatSeconds = grid.lastOrNull()?.let { to - it } ?: 0.0
        val edges = if (endBeatSeconds in (beatSeconds * 0.50)..(beatSeconds * 1.50)) grid + to else grid
        val beatFeatures = aggregateBeats(analysis.structureFrames, edges, beatSeconds)
        val radius = minOf(2 * beatsPerBar, beatFeatures.size / 3)
        val similarity = if (radius >= beatsPerBar && beatFeatures.count { it != null } >= 2 * radius) {
            selfSimilarity(beatFeatures)
        } else emptyArray()
        val boundaries = if (similarity.isNotEmpty()) {
            val novelty = footeNovelty(similarity, beatFeatures, radius)
            snapBoundaries(novelty, edges, barStarts, from, barSeconds)
        } else emptyList()

        val structuralSpans = spans(from, to, boundaries)
        val drops = structuralSpans.zipWithNext().mapNotNull { (left, right) ->
            val boundary = right.start
            val before = profile(windowBars, Span(maxOf(left.start, boundary - barSeconds), boundary))
            val after = profile(windowBars, Span(boundary, minOf(right.end, boundary + barSeconds)))
            boundary.takeIf { isDrop(before, after) }
        }
        val firstDrop = drops.firstOrNull()
        val firstVocal = firstSustainedVocal(windowBars)
        val atHead = from <= EDGE_TOLERANCE_SEC
        val atEnd = durationSec - to <= EDGE_TOLERANCE_SEC

        val firstMainEvent = listOfNotNull(firstVocal, firstDrop).minOrNull()
        val introLimit = firstMainEvent ?: boundaries.firstOrNull()
        val introEnd = introLimit?.takeIf {
            if (!atHead || it <= from) return@takeIf false
            val opening = profile(windowBars, Span(from, it))
            val after = structuralSpans.getOrNull(1)?.let { span -> profile(windowBars, span) }
            opening.rms >= AUDIBLE_RMS && opening.vocalScore < 0.45 &&
                (firstMainEvent != null || (after != null && after.rms >= opening.rms * 1.18))
        }
        if (boundaries.isEmpty() && introEnd == null) return Result()

        val tailSpan = structuralSpans.last()
        val outroStart = boundaries.lastOrNull()?.takeIf {
            if (!atEnd || it in drops) return@takeIf false
            val tail = profile(windowBars, tailSpan)
            val beforeTail = profile(windowBars, structuralSpans[structuralSpans.lastIndex - 1])
            tail.rms >= AUDIBLE_RMS && tail.vocalScore < 0.45 &&
                (tail.rms <= beforeTail.rms * 0.80 || tail.vocalScore + 0.18 <= beforeTail.vocalScore)
        }

        val sections = spans(from, to, (boundaries + listOfNotNull(introEnd)).distinct().sorted())
        val audibleBars = windowBars.filter { it.rms >= AUDIBLE_RMS }
        val referenceRms = median(audibleBars.map { it.rms })
        val referenceVocal = median(audibleBars.map { it.vocalScore })
        val beatSpans = sections.map { span ->
            beatFeatures.indices.filter { edges[it] >= span.start - beatSeconds * 0.20 && edges[it] < span.end - beatSeconds * 0.20 }
        }
        val labeled = sections.mapIndexed { index, span ->
            val current = profile(windowBars, span)
            val highImpact = current.rms >= referenceRms * 1.12 ||
                (current.rms >= referenceRms * 0.95 && current.vocalScore >= maxOf(VOCAL_THRESHOLD, referenceVocal + 0.08))
            val label = when {
                introEnd != null && span.end <= introEnd -> Label.INTRO
                span.start == outroStart -> Label.OUTRO
                span.start in drops -> Label.DROP
                highImpact && similarity.isNotEmpty() && beatSpans.indices.any {
                    abs(index - it) > 1 && repeats(similarity, beatSpans[index], beatSpans[it])
                } -> Label.CHORUS
                current.vocalScore >= 0.45 -> Label.VERSE
                else -> Label.UNKNOWN
            }
            Section(span.start, span.end, label)
        }

        val gridStarts = barStarts.toSet()
        val mixIn = if (introEnd != null) {
            cueStarts(windowBars, gridStarts, Span(from, introEnd), barSeconds, needNext = false)
        } else emptyList()
        val mixOut = if (atEnd && boundaries.isNotEmpty() && tailSpan.start !in drops) {
            cueStarts(windowBars, gridStarts, tailSpan, barSeconds, needNext = true)
        } else emptyList()
        return Result(labeled, introEnd, outroStart, mixIn, mixOut, firstDrop)
    }

    private fun spans(from: Double, to: Double, boundaries: List<Double>): List<Span> =
        (listOf(from) + boundaries + to).zipWithNext { start, end -> Span(start, end) }

    private fun aggregateBeats(
        frames: List<MixFeatures.StructureFrame>, edges: List<Double>, beatSeconds: Double
    ): List<BeatFeature?> {
        var frameIndex = 0
        return edges.zipWithNext { start, end ->
            while (frameIndex < frames.size && frames[frameIndex].timeSec < start) frameIndex++
            val chroma = DoubleArray(frames.first().chroma.size)
            val mfcc = DoubleArray(frames.first().mfcc.size)
            val first = frameIndex
            while (frameIndex < frames.size && frames[frameIndex].timeSec < end) {
                val frame = frames[frameIndex++]
                for (i in chroma.indices) chroma[i] += frame.chroma[i]
                for (i in mfcc.indices) mfcc[i] += frame.mfcc[i]
            }
            val count = frameIndex - first
            if (count == 0 || end - start !in (beatSeconds * 0.3)..(beatSeconds * 2.2)) return@zipWithNext null
            val chromaNorm = sqrt(chroma.sumOf { it * it })
            if (chromaNorm > 0.0) for (i in chroma.indices) chroma[i] /= chromaNorm
            for (i in mfcc.indices) mfcc[i] /= count.toDouble()
            BeatFeature(chroma, mfcc, chromaNorm > 0.0)
        }
    }

    private fun selfSimilarity(features: List<BeatFeature?>): Array<DoubleArray> {
        val valid = features.filterNotNull()
        val mfccScale = DoubleArray(valid.first().mfcc.size) { coefficient ->
            val mean = valid.sumOf { it.mfcc[coefficient] } / valid.size
            val variance = valid.sumOf {
                val centered = it.mfcc[coefficient] - mean
                centered * centered
            } / valid.size
            // 固定最小尺度，避免把接近常量的 MFCC 项的微小波动放大。
            sqrt(variance).coerceAtLeast(1.5)
        }
        val matrix = Array(features.size) { DoubleArray(features.size) { Double.NaN } }
        for ((i, current) in features.withIndex()) {
            if (current == null) continue
            for (j in 0..i) {
                val other = features[j] ?: continue
                val mfccDistance = mfccScale.indices.sumOf { coefficient ->
                    val delta = (current.mfcc[coefficient] - other.mfcc[coefficient]) / mfccScale[coefficient]
                    delta * delta
                } / mfccScale.size
                val timbre = exp(-mfccDistance)
                val similarity = if (current.hasChroma && other.hasChroma) {
                    val pitch = current.chroma.indices.sumOf { current.chroma[it] * other.chroma[it] }
                    (pitch + timbre) * 0.5
                } else timbre
                matrix[i][j] = similarity
                matrix[j][i] = similarity
            }
        }
        return matrix
    }

    private fun footeNovelty(matrix: Array<DoubleArray>, beats: List<BeatFeature?>, radius: Int): DoubleArray {
        val weights = DoubleArray(radius) {
            val distance = (it + 0.5) / radius
            exp(-2.0 * distance * distance)
        }
        val scores = DoubleArray(beats.size) { Double.NaN }
        for (index in radius..(beats.size - radius)) {
            val before = IntArray(radius) { index - 1 - it }
            val after = IntArray(radius) { index + it }
            val minimum = (radius * 3 + 3) / 4
            if (before.count { beats[it] != null } < minimum || after.count { beats[it] != null } < minimum) continue
            // Foote 棋盘核将左右各自的相似性与跨边界的相似性对比。
            val within = (weightedSimilarity(matrix, before, before, weights) +
                weightedSimilarity(matrix, after, after, weights)) * 0.5
            scores[index] = (within - weightedSimilarity(matrix, before, after, weights)).coerceAtLeast(0.0)
        }
        return scores
    }

    private fun weightedSimilarity(matrix: Array<DoubleArray>, first: IntArray, second: IntArray, weights: DoubleArray): Double {
        var sum = 0.0
        var weightSum = 0.0
        for (i in first.indices) {
            for (j in second.indices) {
                val value = matrix[first[i]][second[j]]
                if (first[i] == second[j] || !value.isFinite()) continue
                val weight = weights[i] * weights[j]
                sum += value * weight
                weightSum += weight
            }
        }
        return if (weightSum > 0.0) sum / weightSum else 0.0
    }

    private fun snapBoundaries(
        scores: DoubleArray, beats: List<Double>, bars: List<Double>, from: Double, barSeconds: Double
    ): List<Double> {
        val valid = scores.filter { it.isFinite() }
        if (valid.isEmpty()) return emptyList()
        val center = median(valid)
        val deviation = median(valid.map { abs(it - center) })
        val threshold = (center + 2.5 * deviation + 0.015).coerceIn(MIN_NOVELTY, 0.25)
        fun scoreAt(index: Int) = scores.getOrNull(index)?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val peaks = scores.indices.filter { index ->
            val score = scores[index]
            score >= threshold && score >= scoreAt(index - 1) && score > scoreAt(index + 1)
        }.sortedByDescending { scores[it] }
        val selected = mutableListOf<Int>()
        for (peak in peaks) {
            val nearest = bars.indices.minByOrNull { abs(bars[it] - beats[peak]) } ?: continue
            if (bars[nearest] <= from || abs(bars[nearest] - beats[peak]) > barSeconds * 0.55) continue
            if (selected.all { abs(it - nearest) >= 2 }) selected.add(nearest)
        }
        return selected.sorted().map { bars[it] }
    }

    private fun profile(bars: List<MixFeatures.Bar>, span: Span): Profile {
        var duration = 0.0
        var energy = 0.0
        var vocal = 0.0
        var bass = 0.0
        var flux = 0.0
        for (bar in bars) {
            val seconds = minOf(bar.endSec, span.end) - maxOf(bar.startSec, span.start)
            if (seconds <= 0.0) continue
            val barEnergy = bar.rms * bar.rms * seconds
            energy += barEnergy
            vocal += bar.vocalScore * seconds
            bass += barEnergy * bar.bassRatio
            flux += bar.spectralFlux * seconds
            duration += seconds
        }
        return if (duration > 0.0) {
            Profile(sqrt(energy / duration), vocal / duration, if (energy > 0.0) bass / energy else 0.0, flux / duration)
        } else Profile(0.0, 0.0, 0.0, 0.0)
    }

    private fun isDrop(before: Profile, after: Profile): Boolean =
        after.rms >= maxOf(AUDIBLE_RMS, before.rms * 1.45) && after.bassRatio >= 0.30 &&
            (after.bassRatio >= before.bassRatio + 0.15 || after.flux >= maxOf(0.002, before.flux * 1.45))

    private fun firstSustainedVocal(bars: List<MixFeatures.Bar>): Double? =
        bars.zipWithNext().firstOrNull { (first, next) ->
            abs(first.endSec - next.startSec) <= EDGE_TOLERANCE_SEC &&
                first.rms >= AUDIBLE_RMS && next.rms >= AUDIBLE_RMS &&
                first.vocalScore >= VOCAL_THRESHOLD && next.vocalScore >= VOCAL_THRESHOLD
        }?.first?.startSec

    private fun repeats(matrix: Array<DoubleArray>, first: List<Int>, second: List<Int>): Boolean {
        val size = minOf(first.size, second.size)
        if (size < 4 || size < maxOf(first.size, second.size) * 0.65) return false
        var sum = 0.0
        var count = 0
        for (index in 0 until size) {
            val value = matrix[first[index * first.size / size]][second[index * second.size / size]]
            if (!value.isFinite()) continue
            sum += value
            count++
        }
        return count >= size * 0.75 && sum / count >= 0.83
    }

    private fun cueStarts(
        bars: List<MixFeatures.Bar>, grid: Set<Double>, span: Span, barSeconds: Double, needNext: Boolean
    ): List<Double> {
        fun usable(bar: MixFeatures.Bar) = bar.startSec in grid && bar.startSec >= span.start && bar.endSec <= span.end &&
            bar.endSec - bar.startSec >= barSeconds * 0.60 && bar.rms >= AUDIBLE_RMS && bar.vocalScore < VOCAL_THRESHOLD

        return bars.mapIndexedNotNull { index, bar ->
            if (!usable(bar)) return@mapIndexedNotNull null
            val next = bars.getOrNull(index + 1)
            if (needNext && (next == null || !usable(next) || abs(bar.endSec - next.startSec) > EDGE_TOLERANCE_SEC)) {
                return@mapIndexedNotNull null
            }
            bar.startSec
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) * 0.5
    }
}
