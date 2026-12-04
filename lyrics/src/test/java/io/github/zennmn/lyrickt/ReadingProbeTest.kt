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
        val report = buildString {
            append("timing=").append(song.timing).append('\n')
            for ((i, line) in song.lines.withIndex()) {
                if (i > 5) break
                append(i)
                append(" main.pron=[").append(line.main.pronunciation).append(']')
                append(" tokens=").append(line.main.tokens.size)
                append(" withReadings=").append(line.main.tokens.count { it.pronunciation.isNotBlank() })
                append(" bg.pron=[").append(line.background.pronunciation).append(']')
                append('\n')
            }
        }
        println("PROBE-BEGIN " + report.replace('\n', '|') + " PROBE-END")
        throw AssertionError("probe")
    }
}
