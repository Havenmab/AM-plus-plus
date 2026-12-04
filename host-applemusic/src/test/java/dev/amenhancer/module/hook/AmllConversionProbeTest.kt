package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Temporary probe: does the Apple-format conversion keep the reading lane? */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AmllConversionProbeTest {
    @Test
    fun probe() {
        val xml = requireNotNull(javaClass.classLoader?.getResourceAsStream("ttml/807049254.ttml"))
            .bufferedReader().readText()
        val conversion = AmllTtmlFormatConverter.toAppleFormat(xml)
        println(
            "AMPP-CONV converted=" + conversion.converted +
                " hasTransliterations=" + conversion.ttml.contains("<transliterations") +
                " hasXroman=" + conversion.ttml.contains("x-roman"),
        )
        val song = runBlocking { TtmlLyricsParser.parse(conversion.ttml) }
        val report = (0..3).joinToString(" | ") { i ->
            val line = song.lines[i]
            i.toString() + " pron=[" + line.main.pronunciation.take(18) + "] toks=" + line.main.tokens.size +
                " withReadings=" + line.main.tokens.count { it.pronunciation.isNotBlank() }
        }
        println("AMPP-CONVPARSE timing=" + song.timing + " " + report)
        throw AssertionError("probe done")
    }
}
