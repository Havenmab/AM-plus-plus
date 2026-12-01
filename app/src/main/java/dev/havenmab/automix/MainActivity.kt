package dev.havenmab.automix

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import dev.havenmab.automix.AnalysisTiming.Stage
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToLong

class MainActivity : Activity() {

    private data class Track(
        val uri: Uri,
        val features: MixPlanner.Track,
        val beatsEp: String,
        val previewPcm: PreviewPcm? = null,
        val vocal: VocalModel.Result? = null
    )
    private data class Transition(val a: Track, val b: Track, val plan: MixPlan, val timing: AnalysisTiming.Result)

    private class Selection(val uri: Uri) {
        // 由串行分析线程访问，换歌时替换整个选择。
        var analyzed: Track? = null
    }

    private var selectionA: Selection? = null
    private var selectionB: Selection? = null
    private var transition: Transition? = null
    private var previousMode = TransitionMode.STRETCH
    @Volatile private var analysisRevision = 0
    @Volatile private var playbackRevision = 0

    private lateinit var log: TextView
    private lateinit var btnPlay: Button
    private lateinit var tempoSyncBox: CheckBox
    private lateinit var bassBox: CheckBox
    private lateinit var transitionPicker: Spinner
    private val io = Executors.newSingleThreadExecutor()
    private val vocalModel = lazy(LazyThreadSafetyMode.NONE) { VocalModel.open { assets.open(VocalModel.ASSET_NAME) } }
    private var track: AudioTrack? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        val title = TextView(this).apply { text = "AutoMix Lab"; textSize = 22f }
        log = TextView(this).apply {
            text = "选择 A（当前歌）与 B（下一首），再点“分析”"
            textSize = 14f
            setPadding(0, 20, 0, 20)
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pickA = Button(this).apply { text = "选择 A" }
        val pickB = Button(this).apply { text = "选择 B" }
        row1.addView(pickA, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row1.addView(pickB, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        tempoSyncBox = CheckBox(this).apply {
            text = "同步节拍（保持原调）"
            isChecked = true
        }
        bassBox = CheckBox(this).apply {
            text = "低频交接（A 收低频 / B 放低频）"
            isChecked = false
        }
        transitionPicker = Spinner(this).apply {
            contentDescription = "切换类型"
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, listOf("自动选型", "顺序播放（NO_MIX）"))
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        val analyze = Button(this).apply { text = "分析（节拍与混音规划）" }
        val play = Button(this).apply { text = "试听过渡"; isEnabled = false }
        val stop = Button(this).apply { text = "停止" }
        btnPlay = play

        listOf(title, log, row1, tempoSyncBox, transitionPicker, bassBox, analyze, play, stop).forEach {
            root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(root)
        pickA.setOnClickListener { pick(1) }
        pickB.setOnClickListener { pick(2) }
        analyze.setOnClickListener { analyzeAll() }
        play.setOnClickListener { playTransition() }
        stop.setOnClickListener { stopPlayback() }
        fun replan() {
            val current = transition ?: return
            stopPlayback()
            val plan = setTransition(current.a, current.b, current.timing)
            log.text = analysisSummary(current.a, current.b, current.timing, plan)
        }
        tempoSyncBox.setOnCheckedChangeListener { _, _ -> replan() }
        transitionPicker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = replan()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun pick(code: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, code)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
        when (requestCode) {
            1 -> { selectionA = Selection(uri); log.text = "A 已选择，等待 B" }
            2 -> { selectionB = Selection(uri); log.text = "B 已选择，点“分析”" }
            else -> return
        }
        analysisRevision++
        transition = null
        previousMode = TransitionMode.STRETCH
        btnPlay.isEnabled = false
        btnPlay.text = "试听过渡"
        stopPlayback()
    }

    private fun analyzeAll() {
        val selectedA = selectionA ?: return
        val selectedB = selectionB ?: return
        val revision = ++analysisRevision
        transition = null
        btnPlay.isEnabled = false
        btnPlay.text = "试听过渡"
        stopPlayback()
        log.text = "分析中…（Beat This! 推理与音频特征）\n" + windowStatus()
        io.execute {
            fun isCurrent() = revision == analysisRevision
            if (!isCurrent()) return@execute
            try {
                val timing = AnalysisTiming()
                val cachedA = selectedA.analyzed
                val cachedB = selectedB.analyzed
                val (a, b) = if (cachedA != null && cachedB != null) cachedA to cachedB else {
                    val model = timing.measure(Stage.BEATS) { BeatModel(this) }
                    try {
                        val a = cachedA ?: analyzeOne(selectedA.uri, model, tail = true, timing, ::isCurrent) ?: return@execute
                        val b = cachedB ?: analyzeOne(selectedB.uri, model, tail = false, timing, ::isCurrent) ?: return@execute
                        a to b
                    } finally {
                        timing.measure(Stage.BEATS) { model.close() }
                    }
                }
                if (!isCurrent()) return@execute
                val playable = a.features.bpm > 0 && b.features.bpm > 0 &&
                    a.features.durationSec > 0 && b.features.durationSec > 0
                if (playable) {
                    selectedA.analyzed = a
                    selectedB.analyzed = b
                }
                val elapsed = timing.result()
                runOnUiThread {
                    if (!isCurrent()) return@runOnUiThread
                    val plan = if (playable) setTransition(a, b, elapsed) else null
                    log.text = analysisSummary(a, b, elapsed, plan)
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                runOnUiThread { if (revision == analysisRevision) log.text = "分析失败：" + msg }
            }
        }
    }

    private fun analyzeOne(
        uri: Uri, model: BeatModel, tail: Boolean, timing: AnalysisTiming, isCurrent: () -> Boolean
    ): Track? {
        if (!isCurrent()) return null
        val pcm = timing.measure(Stage.DECODE) { AudioDecoder.decode(this, uri, MixFeatures.SAMPLE_RATE, 2) }
        if (!isCurrent()) return null
        // 节拍模型沿用首声道，特征分析用双声道计算中置与侧向能量。
        val samples = pcm.samples
        val channels = pcm.channels
        val res = timing.measure(Stage.BEATS) { model.analyze(FloatArray(pcm.frames) { samples[it * channels] }) }
        if (!isCurrent()) return null
        val durationSec = pcm.seconds()
        val range = MixFeatures.analysisWindow(pcm.frames, tail)
        val mdx = if (pcm.frames > 0) timing.measure(Stage.VOCAL) { vocalModel.value } else null
        val vocalPcm = if (mdx != null) {
            runOnUiThread { if (isCurrent()) log.text = "分析中…（MDX 人声推理）\n" + windowStatus() }
            timing.measure(Stage.DECODE) { decodeVocalWindow(uri, range, tail) }
        } else null
        if (!isCurrent()) return null
        val vocal = if (mdx != null && vocalPcm != null) timing.measure(Stage.VOCAL) {
            mdx.analyze(vocalPcm.pcm, vocalPcm.startSec, isCurrent)
        } else null
        if (!isCurrent()) return null

        val features = timing.measure(Stage.FEATURES) {
            val chunks = vocal?.chunks.orEmpty()
            val analysis = MixFeatures.analyzeWindow(pcm.samples, pcm.channels, range, chunks, collectStructure = true)
            val bars = MixFeatures.aggregateBars(
                analysis.frames, res.beats, res.downbeats, durationSec, range.startSec, range.endSec, chunks
            )
            val structure = StructureAnalysis.analyze(
                analysis, res.beats, res.downbeats, bars, range.startSec, range.endSec, durationSec
            )
            MixPlanner.Track(
                res.bpm, res.beats, res.downbeats, bars, analysis.key, durationSec,
                MixFeatures.firstAudibleSec(pcm.samples, pcm.channels, range),
                analysis.rmsWindows,
                analysis.loudness, range.startSec, range.endSec, structure = structure, medianRms = analysis.medianRms
            )
        }
        return Track(uri, features, res.ep, vocalPcm, vocal)
    }

    private fun decodeVocalWindow(uri: Uri, range: MixFeatures.SampleWindow, tail: Boolean): PreviewPcm? {
        val start = PreviewPcm.frame(range.startSec)
        val end = PreviewPcm.frame(range.endSec)
        // 保留模型的推理时长，窗口其余部分由 HPSS 评分。
        val frames = minOf(end - start, VocalModel.WINDOW_SECONDS.toLong() * Mixer.SR).toInt()
        val first = if (tail) end - frames else start
        val decoded = try {
            decodeWindow(uri, PreviewPcm.seconds(first), PreviewPcm.seconds(frames.toLong()))
        } catch (_: Exception) {
            return null
        }
        if (decoded.frames == 0) return null
        // 裁掉解码器在窗口边缘多给的采样，避免恰好满块时再推理一个残块。
        val pcm = if (decoded.frames > frames) decoded.copy(samples = decoded.samples.copyOf(2 * frames)) else decoded
        return PreviewPcm(first, pcm)
    }

    private fun setTransition(a: Track, b: Track, timing: AnalysisTiming.Result): MixPlan {
        val manual = TransitionType.NO_MIX.takeIf { transitionPicker.selectedItemPosition == 1 }
        val plan = MixPlanner.plan(a.features, b.features, matchTempo = tempoSyncBox.isChecked, previousMode = previousMode,
            manualType = manual)
        when {
            plan.tempoRelation == TempoRelation.DRIFTING -> previousMode = TransitionMode.BRIDGE
            plan.tempoRelation.canBeatMatch -> previousMode = TransitionMode.STRETCH
        }
        transition = Transition(a, b, plan, timing)
        bassBox.isEnabled = plan.transitionType == TransitionType.CROSSFADE && plan.harmonicOverlap == HarmonicOverlap.FULL
        bassBox.isChecked = plan.bassHandoffAt != null
        btnPlay.text = "试听过渡"
        btnPlay.isEnabled = true
        return plan
    }

    private fun windowStatus(): String = "特征窗口：A 尾段 / B 前段，各最多 ${MixFeatures.WINDOW_SECONDS}s"

    private fun analysisSummary(a: Track, b: Track, timing: AnalysisTiming.Result, plan: MixPlan?): String = buildString {
        appendLine(trackSummary("A", a.features))
        appendLine(trackSummary("B", b.features))
        appendLine(timing.statusLine())
        appendLine(beatsSummary(a, b))
        appendLine(windowStatus())
        if (plan == null) {
            append("节拍检测失败")
        } else {
            appendLine(vocalSummary(a, b))
            appendLine(cueSummary(a, b))
            appendLine(planSummary(plan))
            appendLine(alignmentSummary(a, b, Mixer.Preview(plan, b.features.durationSec)))
            append(plan.reason)
        }
    }

    private fun alignmentSummary(a: Track, b: Track, preview: Mixer.Preview): String {
        val alignment = preview.downbeatAlignment(a.features.downbeats, b.features.downbeats)
        return alignment.statusLine() + "\n" + alignment.secondStatusLine()
    }

    private fun cueSummary(a: Track, b: Track): String {
        fun times(candidates: List<Double>): String = if (candidates.isEmpty()) "—" else
            candidates.joinToString(" / ", limit = 4, truncated = "…") { String.format(Locale.ROOT, "%.2fs", it) }
        val out = times(a.features.structure?.mixOutCandidates.orEmpty())
        val into = times(b.features.structure?.mixInCandidates.orEmpty())
        return "候选点 · A 淡出 $out · B 淡入 $into"
    }

    private fun beatsSummary(a: Track, b: Track): String =
        if (a.beatsEp == b.beatsEp) "beats ep=${a.beatsEp}" else "beats ep=A:${a.beatsEp}/B:${b.beatsEp}"

    private fun planSummary(plan: MixPlan): String {
        val vocalB = plan.vocalStartBSec?.let { String.format(Locale.ROOT, "%.2fs", it) } ?: "—"
        return String.format(
            Locale.ROOT,
            "A 交接 · B 从 %.2f 秒原速读入 · A 速度 ×%.3f\n" +
                "plan: %s/%s/%s start=%.2fs dur=%.2fs bars=%d vocalB=%s · %s · B 增益 %+.1f dB",
            plan.bSourceStartSec, plan.tempoRatio, plan.transitionType.name, plan.transitionMode.name, plan.tempoRelation.name,
            plan.transitionStartSec, plan.transitionDurationSec,
            plan.transitionBars, vocalB, plan.harmonicOverlap.name, plan.bGainDb
        )
    }

    private fun trackSummary(label: String, features: MixPlanner.Track): String {
        val lufs = features.loudness?.integratedLufs?.takeIf { it.isFinite() }
        val loudness = if (lufs != null) String.format(Locale.ROOT, "%.1f LUFS", lufs) else "— LUFS"
        return String.format(
            "%s · %.1f s · %.1f BPM · 首拍 %.2fs · %s",
            label, features.durationSec, features.bpm, features.beats.firstOrNull() ?: 0f, loudness
        )
    }

    private fun vocalSummary(a: Track, b: Track): String {
        fun score(track: Track): Double = track.features.bars.maxOfOrNull { it.vocalScore } ?: 0.0
        val results = listOfNotNull(a.vocal, b.vocal)
        val method = if (results.isEmpty()) "HPSS" else "${results.sumOf { it.inferenceMs }}ms"
        val ep = if (results.isNotEmpty()) " ep=" + VocalModel.epName else ""
        return String.format(Locale.ROOT, "vocal: model=%s%s A=%.2f B=%.2f", method, ep, score(a), score(b))
    }

    private fun playTransition() {
        val (ta, tb, plan) = transition ?: return
        stopPlayback()
        val revision = playbackRevision
        val handoff = when {
            !bassBox.isEnabled -> plan.bassHandoffAt
            bassBox.isChecked -> plan.bassHandoffAt ?: 0.5
            else -> null
        }
        val bassNote = when {
            handoff == plan.bassHandoffAt -> ""
            handoff == null -> " · 已手动关闭低频交接"
            else -> " · 已手动开启低频交接"
        }
        val preview = Mixer.Preview(plan, tb.features.durationSec)
        val status = listOf(planSummary(plan), alignmentSummary(ta, tb, preview),
            beatsSummary(ta, tb), vocalSummary(ta, tb))
            .joinToString("\n")
        log.text = "渲染过渡…\n$status"
        io.execute {
            if (revision != playbackRevision) return@execute
            try {
                val pcmA = renderPcm(ta, preview.aDecodeStartSec, preview.aDecodeDurationSec)
                val pcmB = renderPcm(tb, preview.bDecodeStartSec, preview.bDecodeDurationSec)
                if (revision != playbackRevision) return@execute
                check(pcmA.frames > 0 && pcmB.frames > 0) { "过渡窗口没有音频" }
                val mix = preview.render(pcmA, pcmB, handoff)
                val bCoverage = if (pcmB.frames < preview.bRequestedFrames) " bFrames=${pcmB.frames}/${preview.bRequestedFrames}" else ""
                val integrity = RenderIntegrity.scan(mix).statusLine() + bCoverage

                val at = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(Mixer.SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(mix.size * 2)
                    .build()
                try {
                    check(at.write(mix, 0, mix.size) == mix.size) { "试听缓冲区写入失败" }
                } catch (t: Throwable) {
                    at.release()
                    throw t
                }
                runOnUiThread {
                    if (revision != playbackRevision) {
                        at.release()
                        return@runOnUiThread
                    }
                    track = at
                    try {
                        at.play()
                        log.text = "$status\n$integrity\n${plan.reason}$bassNote"
                        val playbackMs = mix.size * 500L / Mixer.SR
                        log.postDelayed({ if (track === at) stopPlayback() }, playbackMs + 200)
                    } catch (t: Throwable) {
                        stopPlayback()
                        log.text = "播放失败：" + (t.message ?: t.javaClass.simpleName)
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                runOnUiThread { if (revision == playbackRevision) log.text = "播放失败：" + msg }
            }
        }
    }

    private fun renderPcm(track: Track, start: Double, duration: Double): AudioDecoder.Pcm =
        track.previewPcm?.read(start, duration) { from, length -> decodeWindow(track.uri, from, length) }
            ?: decodeWindow(track.uri, start, duration)

    private fun decodeWindow(uri: Uri, start: Double, duration: Double): AudioDecoder.Pcm =
        AudioDecoder.decode(this, uri, Mixer.SR, 2, (start * 1_000_000).roundToLong(), (duration * 1_000_000).roundToLong())

    private fun stopPlayback() {
        playbackRevision++
        try { track?.release() } catch (_: Throwable) {}
        track = null
    }

    override fun onDestroy() {
        analysisRevision++
        stopPlayback()
        io.execute { if (vocalModel.isInitialized()) vocalModel.value?.close() }
        io.shutdown()
        super.onDestroy()
    }
}
