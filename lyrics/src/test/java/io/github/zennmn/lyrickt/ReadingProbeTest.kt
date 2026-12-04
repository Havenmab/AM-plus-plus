package io.github.zennmn.lyrickt

import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Temporary probe: prints what the parser makes of one real AMLL TTML file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingProbeTest {
    @Test
    fun probe(): Unit = runBlocking {
        val xml = requireNotNull(javaClass.classLoader?.getResourceAsStream("ttml/807049254.ttml"))
            .bufferedReader().readText()
        val song = TtmlLyricsParser.parse(xml)
        val prepared = NativeLyricsView.prepareSong(song)
        val report = buildString {
            append("timing=").append(song.timing).append('\n')
            for (i in 0..5) {
                val parsed = song.lines[i]
                val kept = prepared.document.lines[i]
                append(i)
                append(" parsed.pron=[").append(parsed.main.pronunciation.take(18)).append(']')
                append(" kept.pron=[").append(kept.main.pronunciation.take(18)).append(']')
                append(" kept.tokens=").append(kept.main.tokens.size)
                append(" kept.withReadings=").append(kept.main.tokens.count { it.pronunciation.isNotBlank() })
                append(" kept.bg=[").append(kept.background.pronunciation.take(14)).append(']')
                append('\n')
            }
        }
        println("PROBE-BEGIN " + report.replace('\n', '|') + " PROBE-END")
        throw AssertionError("probe")
    }
}
