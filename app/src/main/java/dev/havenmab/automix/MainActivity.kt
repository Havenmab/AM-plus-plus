package dev.havenmab.automix

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class MainActivity : Activity() {

    private data class Track(val uri: Uri, val durationSec: Double, val bpm: Double, val firstBeat: Double)

    private var uriA: Uri? = null
    private var uriB: Uri? = null
    private var a: Track? = null
    private var b: Track? = null

    private lateinit var log: TextView
    private lateinit var btnPlay: Button
    private lateinit var wsolaBox: CheckBox
    private lateinit var bassBox: CheckBox
    private val io = Executors.newSingleThreadExecutor()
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

        wsolaBox = CheckBox(this).apply {
            text = "变速不变调（WSOLA）"
            isChecked = true
        }
        bassBox = CheckBox(this).apply {
            text = "低频交接（A 收低频 / B 放低频）"
            isChecked = false
        }
        val analyze = Button(this).apply { text = "分析（模型测速）" }
        val play = Button(this).apply { text = "试听过渡（8 拍）"; isEnabled = false }
        val stop = Button(this).apply { text = "停止" }
        btnPlay = play

        listOf(title, log, row1, wsolaBox, bassBox, analyze, play, stop).forEach {
            root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(root)
        pickA.setOnClickListener { pick(1) }
        pickB.setOnClickListener { pick(2) }
        analyze.setOnClickListener { analyzeAll() }
        play.setOnClickListener { playTransition() }
        stop.setOnClickListener { stopPlayback() }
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
            1 -> { uriA = uri; log.text = "A 已选择，等待 B" }
            2 -> { uriB = uri; log.text = "B 已选择，点“分析”" }
        }
    }

    private fun analyzeAll() {
        val ua = uriA ?: return
        val ub = uriB ?: return
        log.text = "分析中…（解码 + Beat This! 推理）"
        io.execute {
            try {
                val t0 = System.currentTimeMillis()
                val model = BeatModel(this)
                val ta = analyzeOne(ua, model)
                val tb = analyzeOne(ub, model)
                a = ta; b = tb
                val dt = (System.currentTimeMillis() - t0) / 1000.0
                runOnUiThread {
                    log.text = "A: " + String.format("%.1f s · %.1f BPM · 首拍 %.2fs", ta.durationSec, ta.bpm, ta.firstBeat) +
                        "\nB: " + String.format("%.1f s · %.1f BPM · 首拍 %.2fs", tb.durationSec, tb.bpm, tb.firstBeat) +
                        "\n分析耗时 " + String.format("%.1f s", dt) +
                        (if (ta.bpm <= 0 || tb.bpm <= 0) "\n节拍检测失败" else "\n点“试听过渡”")
                    btnPlay.isEnabled = ta.bpm > 0 && tb.bpm > 0
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                runOnUiThread { log.text = "分析失败：" + msg }
            }
        }
    }

    private fun analyzeOne(uri: Uri, model: BeatModel): Track {
        val mono = AudioDecoder.mono(this, uri)
        val res = model.analyze(mono)
        val firstBeat = res.beats.firstOrNull()?.toDouble() ?: 0.0
        return Track(uri, AudioDecoder.durationSec(this, uri), res.bpm, firstBeat)
    }

    private fun playTransition() {
        val ta = a ?: return
        val tb = b ?: return
        stopPlayback()
        val useWsola = wsolaBox.isChecked
        val useBass = bassBox.isChecked
        log.text = if (useWsola) "渲染过渡（WSOLA）…" else "渲染过渡（重采样）…"
        io.execute {
            try {
                val t0 = System.currentTimeMillis()
                val beatA = 60.0 / ta.bpm
                val transSec = beatA * 8
                val leadIn = 2.0
                val aTailStart = max(0.0, ta.durationSec - transSec - leadIn - 1.0)
                val pcmA = AudioDecoder.decode(this, ta.uri, Mixer.SR, 2,
                    (aTailStart * 1_000_000).toLong(), ((ta.durationSec - aTailStart + 0.5) * 1_000_000).toLong())

                // speed ratio applied to B so that its tempo becomes A's tempo
                val speed = (ta.bpm / tb.bpm).coerceIn(0.8, 1.25)
                val needSec = leadIn + transSec + 2.0
                val bWindowOriginal = if (useWsola) needSec / speed else needSec
                val pcmB = AudioDecoder.decode(this, tb.uri, Mixer.SR, 2, 0L,
                    (bWindowOriginal * 1_000_000).toLong())

                val bStartOrig = tb.firstBeat.coerceAtLeast(0.0)
                val mix: ShortArray
                val note: String
                if (useWsola) {
                    // WSOLA factor = output length / input length = bpmB / bpmA.
                    val factor = (tb.bpm / ta.bpm).coerceIn(0.8, 1.25)
                    val stretched = Wsola.stretch(pcmB, factor)
                    mix = Mixer.render(pcmA, 0.0, stretched, bStartOrig * factor, leadIn, transSec, 1.0, useBass)
                    note = "WSOLA ×" + String.format("%.3f", factor)
                } else {
                    mix = Mixer.render(pcmA, 0.0, pcmB, bStartOrig, leadIn, transSec, speed, useBass)
                    note = "重采样 ×" + String.format("%.3f", speed)
                }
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
                at.write(mix, 0, mix.size)
                at.play()
                track = at
                runOnUiThread {
                    log.text = String.format("%s · %.0f → %.0f BPM · 过渡 %.2fs · 渲染 %d ms", note, ta.bpm, tb.bpm, transSec, renderMs)
                }
                Thread.sleep(((leadIn + transSec + 1.2) * 1000).toLong())
                try { at.stop(); at.release() } catch (_: Throwable) {}
                if (track === at) track = null
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                runOnUiThread { log.text = "播放失败：" + msg }
            }
        }
    }

    private fun stopPlayback() {
        try { track?.pause(); track?.flush(); track?.release() } catch (_: Throwable) {}
        track = null
    }

    override fun onDestroy() {
        stopPlayback()
        io.shutdownNow()
        super.onDestroy()
    }
}