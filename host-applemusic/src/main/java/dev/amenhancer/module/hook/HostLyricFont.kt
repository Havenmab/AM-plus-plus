package dev.amenhancer.module.hook

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import java.util.Collections
import java.util.WeakHashMap

/**
 * Apple Music ships its own SF Pro faces inside its APK as resource fonts
 * (`res/font/sf_pro_android_ui.ttf`, plus a rounded variant and the script faces). The lyric
 * component draws with the platform default unless the host hands it a typeface, which is why the
 * rows no longer look like Apple Music's own text.
 *
 * Resolve those faces by name from the host's own resources, weight them exactly like the imported
 * lyrics font is weighted, and fail open: a missing or unreadable face returns null so the rows
 * keep drawing with the platform default instead of dropping text.
 *
 * CJK is left to Android's own fallback chain — Apple Music ships no PingFang face, so a device
 * whose system font is PingFang keeps rendering Chinese with PingFang, and everything else falls
 * back to the platform CJK face.
 */
internal object HostLyricFont {

    /** Ordered preference: Apple Music's UI face first, its rounded face only as a stand-in. */
    private val CANDIDATES = listOf("sf_pro_android_ui", "sf_pro_rounded_android_ui")

    private val bases = Collections.synchronizedMap(WeakHashMap<Context, Typeface>())
    private val weighted = Collections.synchronizedMap(HashMap<Int, Typeface>())

    @Volatile
    private var reportedAbsence = false

    /** The host face at [weight], or null when Apple Music exposes none. */
    fun typeface(context: Context, weight: Int, exactWeight: Boolean): Typeface? {
        val base = base(context) ?: return null
        val face = weight.coerceIn(1, 1000)
        val key = face * 2 + if (exactWeight) 1 else 0
        return synchronized(weighted) {
            weighted[key] ?: create(base, face, exactWeight).also { weighted[key] = it }
        }
    }

    private fun base(context: Context): Typeface? {
        synchronized(bases) {
            bases[context]?.let { return it }
        }
        val resources = context.resources
        for (name in CANDIDATES) {
            val id = runCatching {
                resources.getIdentifier(name, "font", context.packageName)
            }.getOrDefault(0)
            if (id == 0) continue
            val face = runCatching { resources.getFont(id) }.getOrNull() ?: continue
            synchronized(bases) { bases[context] = face }
            return face
        }
        if (!reportedAbsence) {
            reportedAbsence = true
            ModernXposedRuntime.log(
                "AMPP-Lyrics: host SF Pro face is absent, lyric rows use the platform typeface",
            )
        }
        return null
    }

    private fun create(base: Typeface, weight: Int, exactWeight: Boolean): Typeface =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(base, weight, exactWeight)
            } else {
                Typeface.create(base, if (weight >= 600) Typeface.BOLD else Typeface.NORMAL)
            }
        }.getOrNull() ?: base
}
