package dev.amenhancer.module.lyrics

import kotlinx.coroutines.runBlocking
import io.github.zennmn.lyrickt.TtmlLyricsParser
import org.junit.Test

/** Temporary probe: does the Apple-format conversion keep the reading lane? */
class AmllConversionProbeTest {
    @Test
    fun probe() {
        val xml = requireNotNull(javaClass.classLoader?.getResourceAsStream("ttml/807049254.ttml"))
            .bufferedReader().readText()
        val conversion = AmllTtmlFormatConverter.toAppleFormat(xml)
        val converted = conversion.ttml
        println(
            "AMPP-CONV converted=" + conversion.converted +
                " hasTransliterations=" + converted.contains("<transliterations") +
                " hasXroman=" + converted.contains("x-roman") +
                " len=" + converted.length,
        )
        val song = runBlocking { TtmlLyricsParser.parse(converted) }
        val report = (0..3).joinToString(" | ") { i ->
            val line = song.lines[i]
            i.toString() + " pron=[" + line.main.pronunciation.take(16) + "] toks=" + line.main.tokens.size +
                " withReadings=" + line.main.tokens.count { it.pronunciation.isNotBlank() }
        }
        println("AMPP-CONVPARSE timing=" + song.timing + " " + report)
        throw AssertionError("probe done")
    }
}
