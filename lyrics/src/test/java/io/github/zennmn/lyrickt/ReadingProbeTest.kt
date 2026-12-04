package io.github.zennmn.lyrickt

import android.app.Activity
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Temporary probe: lays the real file out and prints the render decisions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingProbeTest {
    @Test
    fun probe(): Unit = runBlocking {
        val xml = requireNotNull(javaClass.classLoader?.getResourceAsStream("ttml/807049254.ttml"))
            .bufferedReader().readText()
        val song = TtmlLyricsParser.parse(xml)
        println("AMPP-PARSE lines=" + song.lines.size + " pron0=[" + song.lines[0].main.pronunciation.take(14) + "]")
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(song, 33_000L)
            view.showAnnotations(translation = false, pronunciation = true)
            view.layoutForTest()
            println("AMPP-LAID-COUNT rows=" + (0 until view.childCount).size)
        }
        throw AssertionError("probe done")
    }
}
