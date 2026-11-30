package dev.havenmab.automix

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToLong

class MainActivity : Activity() {

    private data class Track(
        val uri: Uri,
        val features: MixPlanner.Track,
        val previewPcm: PreviewPcm? = null,
        val vocal: VocalModel.Result? = null
    )
    private data class Transition(val a: Track, val b: Track, val plan: MixPlan)

    private class Selection(val uri: Uri) {
        // 由串行分析线程访问，换歌时替换整个选择。
        var analyzed: Track? = null
    }

    private var selectionA: Selection? = null
    private var selectionB: Selection? = null
    private var transition: Transition? = null
    @Volatile private var analysisRevision = 0
    @Volatile private var playbackRevision = 0

    private lateinit var log: TextView
    private lateinit var btnPlay: Button
    private lateinit var tempoSyncBox: CheckBox
    private lateinit var bassBox: CheckBox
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
        val analyze = Button(this).apply { text = "分析（节拍与混音规划）" }
        val play = Button(this).apply { text = "试听过渡"; isEnabled = false }
        val stop = Button(this).apply { text = "停止" }
        btnPlay = play

        listOf(title, log, row1, tempoSyncBox, bassBox, analyze, play, stop).forEach {
            root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(root)
        pickA.setOnClickListener { pick(1) }
        pickB.setOnClickListener { pick(2) }
        analyze.setOnClickListener { analyzeAll() }
        play.setOnClickListener { playTransition() }
        stop.setOnClickListener { stopPlayback() }
        tempoSyncBox.setOnCheckedChangeListener { _, _ ->
            val current = transition ?: return@setOnCheckedChangeListener
            stopPlayback()
            val plan = setTransition(current.a, current.b)
            log.text = planSummary(plan) + "\n" + vocalSummary(current.a, current.b) + "\n" + plan.reason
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
        log.text = "分析中…（Beat This! 推理与音频特征）"
        io.execute {
            fun isCurrent() = revision == analysisRevision
            if (!isCurrent()) return@execute
            try {
                val t0 = System.currentTimeMillis()
                val cachedA = selectedA.analyzed
                val cachedB = selectedB.analyzed
                val needsAnalysis = cachedA == null || cachedB == null
                val (a, b) = if (cachedA != null && cachedB != null) cachedA to cachedB else {
                    BeatModel(this).use { model ->
                        val a = cachedA ?: analyzeOne(selectedA.uri, model)
                        if (!isCurrent()) return@execute
                        a to (cachedB ?: analyzeOne(selectedB.uri, model))
                    }
                }
                if (!isCurrent()) return@execute
                val playable = a.features.bpm > 0 && b.features.bpm > 0 &&
                    a.features.durationSec > 0 && b.features.durationSec > 0
                val model = if (playable && needsAnalysis) vocalModel.value else null
                if (model != null) runOnUiThread {
                    if (isCurrent()) log.text = "分析中…（MDX 人声推理）"
                }
                val ta = if (model != null && cachedA == null) analyzeVocals(a, model, tail = true, isCurrent = ::isCurrent) else a
                if (!isCurrent()) return@execute
                if (playable) selectedA.analyzed = ta
                val tb = if (model != null && cachedB == null) analyzeVocals(b, model, tail = false, isCurrent = ::isCurrent) else b
                if (!isCurrent()) return@execute
                if (playable) selectedB.analyzed = tb
                val dt = (System.currentTimeMillis() - t0) / 1000.0
                runOnUiThread {
                    if (!isCurrent()) return@runOnUiThread
                    val plan = if (playable) setTransition(ta, tb) else null
                    log.text = trackSummary("A", ta.features) + "\n" + trackSummary("B", tb.features) +
                        String.format("\n分析耗时 %.1f s", dt) +
                        (if (plan == null) "\n节拍检测失败" else
                            "\n" + vocalSummary(ta, tb) + "\n" + planSummary(plan) + "\n" + plan.reason)
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                runOnUiThread { if (revision == analysisRevision) log.text = "分析失败：" + msg }
            }
        }
    }

    private fun analyzeOne(uri: Uri, model: BeatModel): Track {
        val pcm = AudioDecoder.decode(this, uri, MixFeatures.SAMPLE_RATE, 2)
        // 节拍模型沿用首声道，特征分析用双声道计算中置与侧向能量。
        val mono = FloatArray(pcm.frames) { pcm.samples[it * pcm.channels] }
        val res = model.analyze(mono)
        val durationSec = pcm.seconds()
        val features = MixFeatures.analyze(pcm.samples, pcm.channels)
        val bars = MixFeatures.aggregateBars(features.frames, res.beats, res.downbeats, durationSec)
        return Track(uri, MixPlanner.Track(
            res.bpm, res.beats, res.downbeats, bars, features.key, durationSec,
            MixFeatures.firstAudibleSec(pcm.samples, pcm.channels), MixFeatures.rmsWindows(pcm.samples, pcm.channels),
            features.loudness
        ))
    }

    private fun analyzeVocals(track: Track, model: VocalModel, tail: Boolean, isCurrent: () -> Boolean): Track {
        if (!isCurrent()) return track
        val total = PreviewPcm.frame(track.features.durationSec)
        val frames = minOf(total, (VocalModel.WINDOW_SECONDS * Mixer.SR).toLong())
        if (frames <= 0) return track
        val first = if (tail) total - frames else 0L
        val decoded = try {
            decodeWindow(track.uri, PreviewPcm.seconds(first), PreviewPcm.seconds(frames))
        } catch (_: Exception) {
            return track
        }
        if (decoded.frames == 0 || !isCurrent()) return track
        // 裁掉解码器在窗口边缘多给的采样，避免刚满两块时再推理一个残块。
        val pcm = if (decoded.frames > frames) decoded.copy(samples = decoded.samples.copyOf(2 * frames.toInt())) else decoded
        val window = PreviewPcm(first, pcm)
        val vocal = model.analyze(window.pcm, window.startSec, isCurrent)
        return track.copy(
            features = track.features.copy(bars = MixFeatures.withModelVocalScores(track.features.bars, vocal?.chunks)),
            previewPcm = window,
            vocal = vocal
        )
    }

    private fun setTransition(a: Track, b: Track): MixPlan {
        val plan = MixPlanner.plan(a.features, b.features, matchTempo = tempoSyncBox.isChecked)
        transition = Transition(a, b, plan)
        bassBox.isChecked = plan.bassHandoffAt != null
        btnPlay.text = "试听过渡"
        btnPlay.isEnabled = true
        return plan
    }

    private fun planSummary(plan: MixPlan): String {
        val vocalB = plan.vocalStartBSec?.let { String.format(Locale.ROOT, "%.2fs", it) } ?: "—"
        return String.format(
            Locale.ROOT,
            "A 开始淡出 · B 从 %.2f 秒原速读入 · A 速度 ×%.3f\n" +
                "plan: %s start=%.2fs dur=%.2fs bars=%d vocalB=%s · B 增益 %+.1f dB",
            plan.bSourceStartSec, plan.tempoRatio, plan.transitionMode.name, plan.transitionStartSec, plan.transitionDurationSec,
            plan.transitionBars, vocalB, plan.bGainDb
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
        fun score(track: Track, tail: Boolean): Double {
            track.vocal?.chunks?.maxOfOrNull { it.score }?.let { return it }
            val duration = track.features.durationSec
            val start = if (tail) (duration - VocalModel.WINDOW_SECONDS).coerceAtLeast(0.0) else 0.0
            val end = minOf(duration, start + VocalModel.WINDOW_SECONDS)
            return track.features.bars.filter { it.startSec < end && it.endSec > start }.maxOfOrNull { it.vocalScore } ?: 0.0
        }
        val results = listOfNotNull(a.vocal, b.vocal)
        val method = if (results.isEmpty()) "HPSS" else "${results.sumOf { it.inferenceMs }}ms"
        val ep = if (method == "model") " ep=" + VocalModel.epName else ""
        return String.format(Locale.ROOT, "vocal: model=%s%s A=%.2f B=%.2f", method, ep, score(a, true), score(b, false))
    }

    private fun playTransition() {
        val (ta, tb, plan) = transition ?: return
        stopPlayback()
        val revision = playbackRevision
        val handoff = if (bassBox.isChecked) plan.bassHandoffAt ?: 0.5 else null
        val bassNote = when {
            handoff == plan.bassHandoffAt -> ""
            handoff == null -> " · 已手动关闭低频交接"
            else -> " · 已手动开启低频交接"
        }
        val vocalStatus = vocalSummary(ta, tb)
        log.text = "渲染过渡…\n" + planSummary(plan) + "\n" + vocalStatus
        io.execute {
            if (revision != playbackRevision) return@execute
            try {
                val t0 = System.currentTimeMillis()
                val preview = Mixer.Preview(plan, tb.features.durationSec)
                val pcmA = renderPcm(ta, preview.aDecodeStartSec, preview.aDecodeDurationSec)
                val pcmB = renderPcm(tb, preview.bDecodeStartSec, preview.bDecodeDurationSec)
                if (revision != playbackRevision) return@execute
                check(pcmA.frames > 0 && pcmB.frames > 0) { "过渡窗口没有音频" }
                val mix = preview.render(pcmA, pcmB, handoff)
                val renderMs = System.currentTimeMillis() - t0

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
                        log.text = planSummary(plan) + "\n" + vocalStatus +
                            String.format("\n渲染 %d ms%s\n%s", renderMs, bassNote, plan.reason)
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