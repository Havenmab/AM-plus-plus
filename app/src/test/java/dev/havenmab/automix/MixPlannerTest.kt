package dev.havenmab.automix

import org.junit.Test

import kotlin.math.abs
import kotlin.math.ceil

class MixPlannerTest {
    private val cMajor = MixFeatures.Key(0, true)

    @Test
    fun plansAgainstTheFirstVocalBarFromModelScores() {
        val a = track()
        val b = track(vocals = { it == 0 || it >= 3 })
        val chunks = listOf(VocalModel.Chunk(0.0, 6.0, 0.01), VocalModel.Chunk(6.0, 12.0, 0.9))
        val scored = b.copy(bars = MixFeatures.withModelVocalScores(b.bars, chunks))
        check(MixPlanner.plan(a, b).vocalStartBSec == 0.0)
        val plan = MixPlanner.plan(a, scored)
        check(plan.vocalStartBSec == 6.0 && plan.transitionBars == 2 && plan.transitionDurationSec == 4.0) { plan }
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 5.85) { plan }
    }

    @Test
    fun keepsIntroAheadOfFirstDownbeatAndFadesBeforeTheEnd() {
        val a = track(key = cMajor, vocals = { it in 2..7 }, duration = 100.0)
        val b = track(key = cMajor, vocals = { it >= 6 }, duration = 92.0)
            .copy(downbeats = floatArrayOf(2f, 4f, 6f))
        val plan = MixPlanner.plan(a, b)
        check(plan.bSourceStartSec == 0.0 && plan.bStartSec == plan.transitionStartSec) { plan }
        check(plan.transitionBars == 5) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec < a.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 12.0 - 0.15)
        check(plan.transitionDurationSec == 10.0)
        check("末段人声后" in plan.reason && "前奏第一帧" in plan.reason)
    }

    @Test
    fun shortensToAvoidVocals() {
        val a = track(vocals = { true })
        val b = track(vocals = { it >= 4 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 3 && plan.bSourceStartSec == 0.0) { plan }
        check("B 的 intro 过短" in plan.reason)
    }

    @Test
    fun handlesUnavoidableVocals() {
        val a = track(vocals = { true }, key = cMajor)
        val plan = MixPlanner.plan(a, a)
        check(plan.transitionType == TransitionType.HARD_CUT && plan.transitionBars == 0 && plan.transitionDurationSec == 0.0) { plan }
        check(plan.vocalStartBSec == 0.0 && "人声" in plan.reason)
    }

    @Test
    fun usesCamelotDistanceForHarmonicOverlap() {
        val a = track(key = cMajor)
        val adjacent = MixPlanner.plan(a, track(key = MixFeatures.Key(7, true)))
        check(adjacent.transitionBars == 10 && adjacent.harmonicOverlap == HarmonicOverlap.FULL) { adjacent }
        check(adjacent.transitionType == TransitionType.CROSSFADE && adjacent.bassHandoffAt == adjacent.crossover)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(9, false))).transitionBars == 10)
        check(MixPlanner.plan(a, track()).transitionBars == 12)
        val intermediate = MixPlanner.plan(a, track(key = MixFeatures.Key(2, true)))
        check(intermediate.transitionBars == 8 && intermediate.harmonicOverlap == HarmonicOverlap.BASS_HANDOFF) { intermediate }
        check(intermediate.transitionType == TransitionType.BASS_SWAP && intermediate.bassHandoffAt != null)
        val distant = MixPlanner.plan(a, track(key = MixFeatures.Key(6, true)))
        check(distant.transitionBars == 4 && distant.harmonicOverlap == HarmonicOverlap.FILTERED &&
            distant.transitionType == TransitionType.FILTER_SWEEP) { distant }
    }

    @Test
    fun bridgesTenPercentTempoGapsAtOriginalSpeed() {
        val a = track(bpm = 120.0)
        for (bpm in listOf(132.0, 108.0)) {
            val b = track(bpm = bpm)
            for (matchTempo in listOf(true, false)) {
                val plan = MixPlanner.plan(a, b, matchTempo = matchTempo)
                check(plan.transitionType == TransitionType.BRIDGE && plan.transitionMode == TransitionMode.BRIDGE &&
                    plan.transitionBars in 1..4) { plan }
                check(plan.tempoRatio == 1.0 && plan.stretchTarget == StretchTarget.NONE) { plan }
                val elapsed = checkNotNull(plan.bassHandoffAt) * plan.transitionDurationSec
                check(a.downbeats.any { abs(it - (plan.transitionStartSec + elapsed)) < 1e-8 }) { plan }
                check("原速桥接" in plan.reason && "随 A 重拍换手" in plan.reason) { plan }
            }
        }
    }

    @Test
    fun keepsOneBarForAShortBridgeAndSnapsToTheOutgoingDownbeat() {
        val a = track(bpm = 120.0, duration = 6.9)
        val b = track(bpm = 132.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 1 && plan.transitionMode == TransitionMode.BRIDGE) { plan }
        val handoffSec = checkNotNull(plan.bassHandoffAt) * plan.transitionDurationSec
        check(a.downbeats.any { abs(it - (plan.transitionStartSec + handoffSec)) < 1e-8 }) { plan }
    }

    @Test
    fun stretchesWithinEightPercentIncludingBothLimits() {
        val a = track(bpm = 120.0, key = cMajor)
        for (bpm in listOf(124.0, 129.6, 110.4)) {
            val plan = MixPlanner.plan(a, track(bpm = bpm, key = cMajor))
            check(plan.transitionMode == TransitionMode.STRETCH && plan.stretchTarget == StretchTarget.A_ONLY) { plan }
            // 局部拍长由 Float 拍点相减，允许采样精度内的误差。
            check(abs(plan.tempoRatio - bpm / 120.0) < 1e-5) { plan }
            check("变速同步" in plan.reason) { plan }
        }
    }

    @Test
    fun retainsTempoModeBetweenSeparateEntryAndExitThresholds() {
        val a = track()
        var previous = TransitionMode.STRETCH
        for ((ratio, expected) in listOf(
            1.08 to TransitionMode.STRETCH,
            1.085 to TransitionMode.STRETCH,
            1.09 to TransitionMode.BRIDGE,
            1.08 to TransitionMode.BRIDGE,
            1.075 to TransitionMode.BRIDGE,
            1.06 to TransitionMode.STRETCH
        )) {
            val plan = MixPlanner.plan(a, track(bpm = ratio * a.bpm), previousMode = previous)
            check(plan.transitionMode == expected) { plan }
            check(("处于滞回区" in plan.reason) == (ratio in 1.075..1.085)) { plan }
            if (expected == TransitionMode.STRETCH) check(abs(plan.tempoRatio - ratio) < 1e-5)
            previous = plan.transitionMode
        }
    }

    @Test
    fun choosesLargestWholeBarCandidateWithinVocalAndWindowBudgets() {
        val a = track(key = cMajor, duration = 180.0).copy(analyzedFromSec = 120.0)
        for ((vocalStart, expected) in listOf(0 to 0, 6 to 2, 12 to 5, 20 to 9, 40 to 12, 60 to 12)) {
            val b = track(key = cMajor, duration = 180.0, vocals = { it * 2 >= vocalStart })
                .copy(analyzedToSec = 60.0)
            val plan = MixPlanner.plan(a, b)
            check(plan.transitionBars == expected && plan.transitionStartSec >= 120.0) { plan }
            check(plan.transitionDurationSec == expected * 2.0) { plan }
            if (expected == 0) check(plan.transitionType == TransitionType.HARD_CUT)
            check(plan.bSourceStartSec + plan.transitionDurationSec <= 60.0) { plan }
            if (vocalStart > 0) check(plan.bSourceStartSec + plan.transitionDurationSec <= vocalStart - 0.15)
        }
        val earlierLongerTail = a.copy(rmsWindows = listOf(
            MixFeatures.RmsWindow(120.0, 159.0, 0.2), MixFeatures.RmsWindow(174.0, 180.0, 0.2)
        ))
        val plan = MixPlanner.plan(earlierLongerTail, track(duration = 60.0, key = cMajor, vocals = { it >= 20 }))
        check(plan.transitionBars == 10 && plan.transitionStartSec + plan.transitionDurationSec <= 159.0) { plan }
    }

    @Test
    fun measuresTheIntroToTheEarlierOfTheFirstVocalOrDrop() {
        val a = track(duration = 80.0, key = cMajor).copy(structure = StructureAnalysis.Result(outroStartSec = 40.0))
        val b = track(duration = 60.0, key = cMajor, vocals = { it >= 8 })
        val dropFirst = MixPlanner.plan(a, b.copy(structure = StructureAnalysis.Result(firstDropSec = 10.0)))
        check(dropFirst.transitionBars == 5 && dropFirst.transitionDurationSec == 10.0) { dropFirst }
        check(dropFirst.bSourceStartSec + dropFirst.transitionDurationSec <= 10.0 && "首个 drop" in dropFirst.reason)

        val vocalFirst = MixPlanner.plan(a, b.copy(structure = StructureAnalysis.Result(introEndSec = 20.0, firstDropSec = 18.0)))
        check(vocalFirst.transitionBars == 7 && vocalFirst.transitionDurationSec == 14.0) { vocalFirst }
        check(vocalFirst.bSourceStartSec + vocalFirst.transitionDurationSec <= 15.85 && "首段人声" in vocalFirst.reason)
    }

    @Test
    fun measuresTheAudibleOutroAtTheActualPlaybackSpeed() {
        val a = track(duration = 80.0, key = cMajor).copy(
            analyzedFromSec = 40.0,
            rmsWindows = listOf(MixFeatures.RmsWindow(40.0, 70.0, 0.2), MixFeatures.RmsWindow(70.0, 80.0, 0.0)),
            structure = StructureAnalysis.Result(outroStartSec = 60.2)
        )
        val b = track(bpm = 128.0, key = cMajor).copy(structure = StructureAnalysis.Result(introEndSec = 20.0))
        val stretched = MixPlanner.plan(a, b)
        check(stretched.transitionBars == 3 && stretched.transitionDurationSec == 5.625) { stretched }
        check(stretched.transitionStartSec >= 60.2 &&
            stretched.transitionStartSec + stretched.transitionDurationSec * stretched.tempoRatio <= 70.0) { stretched }
        check("静音尾部" in stretched.reason)

        val original = MixPlanner.plan(a, b, matchTempo = false)
        check(original.tempoRatio == 1.0 && original.transitionBars == 3 && original.transitionDurationSec == 5.625) { original }
        check(original.transitionStartSec >= 60.2 && original.transitionStartSec + original.transitionDurationSec <= 70.0) { original }
    }

    @Test
    fun usesBothStructureCuesWhenTheyFitTheMeasuredLength() {
        val a = track(key = cMajor).copy(structure = StructureAnalysis.Result(
            outroStartSec = 12.0, mixOutCandidates = listOf(8.0, 24.0, 54.0)
        ))
        val b = track(key = MixFeatures.Key(2, true)).copy(
            firstAudibleSec = 2.0,
            structure = StructureAnalysis.Result(firstDropSec = 22.0, mixInCandidates = listOf(0.0, 4.0, 10.0))
        )
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 6 && plan.transitionDurationSec == 12.0) { plan }
        check(plan.transitionStartSec == 24.0 && plan.bSourceStartSec == 4.0 && plan.alignOffsetSec == 0.0) { plan }
        check("结构换出点" in plan.reason && "结构混入点" in plan.reason && "重拍对齐" in plan.reason) { plan }
    }

    @Test
    fun keepsTheAlignedFadeInsideTheMeasuredBounds() {
        val a = track(key = cMajor).copy(structure = StructureAnalysis.Result(
            outroStartSec = 52.1, mixOutCandidates = listOf(52.0, 54.0)
        ))
        val b = track(bpm = 128.0, key = cMajor).copy(
            downbeats = FloatArray(34) { 0.375f + it * 1.875f }, firstAudibleSec = 0.25,
            structure = StructureAnalysis.Result(firstDropSec = 10.2, mixInCandidates = listOf(0.25))
        )
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 4 && plan.transitionDurationSec == 7.5) { plan }
        check(plan.transitionStartSec >= 52.1 && plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= 64.0) { plan }
        check(plan.bSourceStartSec == 0.25 && plan.bSourceStartSec + plan.transitionDurationSec <= 10.2) { plan }
        check(abs(plan.transitionStartSec - plan.alignOffsetSec - 54.0) < 1e-9 && plan.alignOffsetSec < 0.0) { plan }
    }

    @Test
    fun distinguishesUnmeasuredStructureFromAnEmptyIntroOrOutro() {
        val a = track().copy(beats = floatArrayOf(), downbeats = floatArrayOf(), bars = emptyList())
        val b = a.copy(durationSec = 12.5, analyzedToSec = 12.5, structure = StructureAnalysis.Result())
        val unknown = MixPlanner.plan(a, b)
        check(unknown.transitionBars == 6 && unknown.transitionDurationSec == 12.0) { unknown }

        val noIntro = MixPlanner.plan(a, b.copy(structure = StructureAnalysis.Result(firstDropSec = 0.0)))
        check(noIntro.transitionType == TransitionType.HARD_CUT &&
            noIntro.transitionBars == 0 && noIntro.transitionDurationSec == 0.0) { noIntro }

        val noOutro = MixPlanner.plan(a.copy(structure = StructureAnalysis.Result(outroStartSec = 64.0)),
            b.copy(structure = StructureAnalysis.Result(introEndSec = 0.3)))
        check(noOutro.transitionBars == 0 && noOutro.bSourceStartSec + noOutro.transitionDurationSec <= 0.3) { noOutro }

        val silent = MixPlanner.plan(a, b.copy(rmsWindows = listOf(MixFeatures.RmsWindow(0.0, 12.5, 0.0))))
        check(silent.transitionBars == 0 && silent.bRmsDb == Double.NEGATIVE_INFINITY) { silent }
    }

    @Test
    fun preservesAFullBarOfIntro() {
        val b = track().copy(structure = StructureAnalysis.Result(firstDropSec = 2.4))
        val plan = MixPlanner.plan(track(), b)
        check(plan.transitionBars == 1 && plan.transitionDurationSec == 2.0) { plan }
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 2.4) { plan }
    }

    @Test
    fun usesTheLocalIntroMeterWhenItDiffersFromTheRestOfTheTrack() {
        val b = track().copy(
            downbeats = floatArrayOf(0f, 1.5f, 3f, 4.5f) + FloatArray(29) { 6f + it * 2f },
            structure = StructureAnalysis.Result(firstDropSec = 6.1)
        )
        val plan = MixPlanner.plan(track(), b)
        check(plan.transitionBars == 4 && plan.transitionDurationSec == 6.0) { plan }
    }

    @Test
    fun countsAllBarsWhenTheDropFallsExactlyOnAFloatDownbeat() {
        val track = track(bpm = 117.0)
        val drop = track.downbeats[3].toDouble()
        val plan = MixPlanner.plan(track, track.copy(structure = StructureAnalysis.Result(firstDropSec = drop)))
        check(plan.transitionBars == 3 && plan.bSourceStartSec + plan.transitionDurationSec == drop) { plan }
    }

    @Test
    fun measuresSparseDrumIntrosAndOutrosAcrossBriefRhythmicGaps() {
        val track = track().copy(rmsWindows = List(128) {
            MixFeatures.RmsWindow(it * 0.5, it * 0.5 + 0.08, 0.2)
        })
        val a = track.copy(structure = StructureAnalysis.Result(outroStartSec = 50.0))
        val b = track.copy(structure = StructureAnalysis.Result(firstDropSec = 8.4))
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 4 && plan.transitionDurationSec == 8.0) { plan }
        check(plan.transitionStartSec >= 50.0 && plan.bSourceStartSec + plan.transitionDurationSec <= 8.4) { plan }
        check(plan.aRmsDb > -45.0 && plan.bRmsDb > -45.0) { plan }
    }

    @Test
    fun cutsAboveTwentyFivePercentAndBridgesAtTheLimit() {
        val a = track(bpm = 120.0)
        for (bpm in listOf(160.0, 80.0)) {
            val plan = MixPlanner.plan(a, track(bpm = bpm))
            check(plan.transitionMode == TransitionMode.CROSSFADE && plan.tempoRatio == 1.0) { plan }
            check(plan.stretchTarget == StretchTarget.NONE && plan.bassHandoffAt == null) { plan }
            check(plan.tempoRelation == TempoRelation.FAR && plan.transitionType == TransitionType.HARD_CUT &&
                plan.transitionDurationSec == 0.0 && "硬切" in plan.reason) { plan }
        }
        check(MixPlanner.plan(a, track(bpm = 150.0)).transitionMode == TransitionMode.BRIDGE)
        check(MixPlanner.plan(a, track(bpm = 90.0)).transitionMode == TransitionMode.BRIDGE)
    }

    @Test
    fun usesLongOverlapWhenKeysMatchAndTempoIsClose() {
        val a = track(duration = 140.0, bpm = 124.0, key = cMajor)
        val b = track(duration = 100.0, key = cMajor)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 11 && plan.bSourceStartSec == 0.0) { plan }
        check(abs(plan.tempoRatio - 120.0 / 124.0) < 1e-5)
        check(plan.transitionDurationSec == 22.0) { plan }
        val originalSpeed = MixPlanner.plan(a, b, matchTempo = false)
        check(originalSpeed.tempoRatio == 1.0 && originalSpeed.stretchTarget == StretchTarget.NONE)
        check(originalSpeed.transitionMode == TransitionMode.CROSSFADE)
    }

    @Test
    fun alignsStretchedADownbeatToBAtOriginalSpeed() {
        val a = track(duration = 90.0, bpm = 120.0, key = cMajor)
        val b = track(duration = 90.0, bpm = 128.0, key = cMajor, vocals = { it >= 6 })
            .copy(downbeats = FloatArray(42) { 0.375f + it * 1.875f }, firstAudibleSec = 0.125)
        val plan = MixPlanner.plan(a, b)
        check(abs(plan.tempoRatio - 128.0 / 120.0) < 1e-9 && plan.stretchTarget == StretchTarget.A_ONLY)
        val aAnchor = plan.transitionStartSec - plan.alignOffsetSec
        check(a.downbeats.any { abs(it - aAnchor) < 1e-9 })
        val aDownbeatOut = (aAnchor - plan.transitionStartSec) / plan.tempoRatio
        val bDownbeatOut = b.downbeats.first() - plan.bSourceStartSec
        check(abs(aDownbeatOut - bDownbeatOut) <= 1.0 / Mixer.SR)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.bars[6].startSec - 0.15)
    }

    @Test
    fun usesBeatsWhenAHasNoDownbeats() {
        val a = track().copy(downbeats = floatArrayOf(), beats = FloatArray(128) { it * 0.5f + 0.125f })
        val b = track(bpm = 128.0).copy(beats = floatArrayOf(0.25f))
        val plan = MixPlanner.plan(a, b)
        val aAnchor = plan.transitionStartSec - plan.alignOffsetSec
        check(a.beats.any { abs(it - aAnchor) < 1e-9 })
        check(abs(-plan.alignOffsetSec / plan.tempoRatio - 0.25) <= 1.0 / Mixer.SR)
        check("节拍对齐" in plan.reason)
    }

    @Test
    fun echoesOutWhenOnlyAPartialBarFitsBeforeVocals() {
        val a = track()
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.75, 4.0, 0.3, 0.0, 0.8, 0.1)))
            .withAudio(0.0, 64.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionType == TransitionType.ECHO_OUT && plan.transitionBars == 0 && plan.bSourceStartSec == 0.0) { plan }
        check(plan.bStartSec > plan.transitionStartSec && plan.bSourceStartSec <= checkNotNull(plan.vocalStartBSec) - 0.15) { plan }
    }

    @Test
    fun movesTheFadeBeforeThreeSecondsOfSilentA() {
        val a = track(duration = 20.0, vocals = { it == 7 }).withAudio(0.0, 17.0)
        val b = track(duration = 4.0).withAudio(0.0, 4.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars >= 2 && plan.transitionDurationSec >= 4.0) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= 17.05) { plan }
        check(plan.aRmsDb > -45.0 && plan.bRmsDb > -45.0 && "静音尾部" in plan.reason) { plan }
    }

    @Test
    fun skipsSilentLeadAndFitsTheRemainingIntroBeforeVocals() {
        val a = track(duration = 20.0).withAudio(0.0, 20.0)
        val b = track(duration = 20.0, vocals = { it >= 4 }).withAudio(6.0, 20.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionType == TransitionType.ECHO_OUT && plan.transitionBars == 0 &&
            plan.bStartSec > plan.transitionStartSec && plan.bSourceStartSec <= 7.85) { plan }
        check(abs(plan.bSourceStartSec - 6.0) <= 0.05 && plan.bRmsDb > -45.0) { plan }
        check(plan.vocalStartBSec == 8.0 && "避开 B 的静音开头" in plan.reason) { plan }
    }

    @Test
    fun skipsQuietIntroWhenThereIsRoomBeforeVocals() {
        val a = track(duration = 20.0).withAudio(0.0, 20.0)
        val b = track(duration = 20.0, vocals = { it >= 6 }).withAudio(6.0, 20.0)
            .copy(firstAudibleSec = 0.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.bSourceStartSec in 5.95..6.05 && plan.bRmsDb > -45.0) { plan }
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 11.85 + 1e-9) { plan }
    }

    @Test
    fun usesAHardCutWhenTheVocalMarginLeavesNoRoom() {
        val a = track()
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.1, 64.0, 0.3, 0.0, 0.8, 0.1)))
            .withAudio(0.0, 64.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionType == TransitionType.HARD_CUT && plan.transitionBars == 0 && plan.transitionDurationSec == 0.0) { plan }
        check(plan.vocalStartBSec == 0.1 && plan.bSourceStartSec < 0.1 && "前奏不足一拍" in plan.reason) { plan }
    }

    @Test
    fun capsSlowTracksBySeconds() {
        val a = track(duration = 144.0, bpm = 80.0, key = cMajor)
        val plan = MixPlanner.plan(a, a)
        check(plan.transitionBars == 8 && plan.transitionDurationSec == 24.0) { plan }
    }

    @Test
    fun floorsTheCombinedLengthFactorForOverlappingTransitions() {
        val a = track(key = cMajor)
        val b = track(bpm = 150.0, key = MixFeatures.Key(6, true))
        val plan = MixPlanner.plan(a, b)
        // 25 秒乘以 0.25 得 6.25 秒。B 的小节为 1.6 秒。
        check(plan.transitionType == TransitionType.FILTER_SWEEP && plan.transitionBars == 3 &&
            abs(plan.transitionDurationSec - 4.8) < 1e-5) { plan }
    }

    @Test
    fun movesFadeEarlierWhenOutroIsTooShort() {
        val a = track(duration = 100.0, key = cMajor, vocals = { it in 37..47 })
        val b = track(duration = 70.0, key = cMajor, vocals = { it >= 40 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionStartSec < 96.0 && plan.transitionBars == 12) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= a.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec)
        check("已前移" in plan.reason)
    }

    @Test
    fun keepsPlanFreeOfPitchShiftFields() {
        val fields = MixPlan::class.java.declaredFields.map { it.name }
        check(fields.none { it.contains("pitch", ignoreCase = true) || it.contains("semitone", ignoreCase = true) })
    }

    @Test
    fun fitsShortAudio() {
        val a = track(duration = 1.3, bpm = 140.0).copy(downbeats = floatArrayOf(0.9f))
        val b = track(duration = 0.8).copy(downbeats = floatArrayOf(-1f, 0.7f, 0.8f, 9f, Float.NaN))
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionType == TransitionType.ECHO_OUT && plan.transitionBars == 0) { plan }
        check(plan.transitionStartSec <= a.durationSec && plan.bStartSec > plan.transitionStartSec)
        check(plan.bSourceStartSec >= 0.0 && plan.bSourceStartSec < b.durationSec)
        check(runCatching { MixPlanner.plan(a, b.copy(durationSec = 0.0)) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun usesMeasuredBarLength() {
        val track = track(duration = 24.0, beatsPerBar = 3)
        val plan = MixPlanner.plan(track, track)
        check(plan.transitionBars == 16 && plan.transitionDurationSec == 24.0 && plan.transitionStartSec == 0.0) { plan }
    }

    @Test
    fun skipsSilentLeadInToFirstAudibleFrame() {
        val b = track(duration = 30.0).copy(downbeats = floatArrayOf(4.5f), firstAudibleSec = 0.75)
        val plan = MixPlanner.plan(track(), b)
        check(plan.transitionBars == 12 && plan.bSourceStartSec == 0.75) { plan }
        check("有效前奏" in plan.reason)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec)
    }

    @Test
    fun placesBassHandoffOnAnOutgoingDownbeat() {
        val a = track(key = cMajor, bass = 0.6)
        val b = track(key = cMajor).copy(firstAudibleSec = 0.75)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionType == TransitionType.BASS_SWAP) { plan }
        val handoff = checkNotNull(plan.bassHandoffAt)
        check(handoff < 0.5) { plan }
        check(a.downbeats.any { abs(plan.transitionStartSec + handoff * plan.transitionDurationSec - it) < 1e-9 }) { plan }
        check(plan.curve == MixCurve.EQUAL_POWER)
        val louder = MixPlanner.plan(a, track(key = cMajor, rms = { 0.3 }))
        check(louder.bassHandoffAt == louder.crossover && louder.curve == MixCurve.LINEAR)
    }

    @Test
    fun matchesIntegratedLoudnessWithoutAdjustingSmallGapsOrSilence() {
        fun withLufs(lufs: Double, bpm: Double = 120.0) =
            track(bpm = bpm).copy(loudness = MixFeatures.LoudnessAnalysis(lufs, emptyList()))
        val a = withLufs(-20.0)
        check(MixPlanner.plan(a, withLufs(-20.5)).bGainDb == 0.0)
        check(MixPlanner.plan(a, withLufs(-19.5)).bGainDb == 0.0)
        val quieter = MixPlanner.plan(a, withLufs(-26.0, 132.0))
        check(quieter.bGainDb == 6.0 && quieter.preMixLufs == -20.0 && quieter.transitionMode == TransitionMode.BRIDGE)
        check(MixPlanner.plan(a, withLufs(-17.0)).bGainDb == -3.0)
        check(MixPlanner.plan(a, withLufs(Double.NEGATIVE_INFINITY)).bGainDb == 0.0)
    }

    private fun track(
        duration: Double = 64.0,
        bpm: Double = 120.0,
        key: MixFeatures.Key? = null,
        beatsPerBar: Int = 4,
        vocals: (Int) -> Boolean = { false },
        rms: (Int) -> Double = { 0.1 },
        bass: Double = 0.1
    ): MixPlanner.Track {
        val beatSec = 60.0 / bpm
        val beats = FloatArray(ceil(duration / beatSec).toInt()) { (it * beatSec).toFloat() }
        val downbeats = beats.filterIndexed { index, _ -> index % beatsPerBar == 0 }.toFloatArray()
        val bars = downbeats.mapIndexed { i, start ->
            MixFeatures.Bar(
                start.toDouble(), downbeats.getOrNull(i + 1)?.toDouble() ?: duration,
                rms(i), 0.0, if (vocals(i)) 0.8 else 0.1, bass
            )
        }
        return MixPlanner.Track(bpm, beats, downbeats, bars, key, duration)
    }

    private fun MixPlanner.Track.withAudio(from: Double, to: Double): MixPlanner.Track {
        val sampleRate = MixFeatures.SAMPLE_RATE
        val pcm = FloatArray((durationSec * sampleRate).toInt()) { i ->
            val time = i.toDouble() / sampleRate
            if (time >= from && time < to) 0.2f else 0f
        }
        return copy(firstAudibleSec = MixFeatures.firstAudibleSec(pcm), rmsWindows = MixFeatures.rmsWindows(pcm))
    }
}
