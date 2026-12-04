package io.github.zennmn.lyrickt

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingProbeTest {
    @Test
    fun probe(): Unit = runBlocking {
        val xml = requireNotNull(javaClass.classLoader?.getResourceAsStream("ttml/807049254.ttml"))
            .bufferedReader().readText()
        val song = TtmlLyricsParser.parse(xml)
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(song, 33_000L)
            view.showAnnotations(translation = false, pronunciation = true)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            view.measure(
                View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 680, 1200)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            val inks = ArrayList<LyricInkView>()
            fun collect(v: View) {
                if (v is LyricInkView) inks.add(v)
                if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
            collect(view)
            println("AMPP-INK-VIEWS=" + inks.size)
            inks.take(2).forEachIndexed { index, ink ->
                println("AMPP-ROW" + index + "=" + ink.debugBlocks().joinToString(" | "))
            }
        }
        throw AssertionError("probe done")
    }
}
