package dev.amenhancer.glass

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.icons.SfSymbol

data class GlassTab(
    val id: Int,
    val title: String,
    val icon: Drawable?,
    val enabled: Boolean,
    /**
     * Marks the detachable search destination. Hosts that cannot resolve it leave this
     * false, and the bar keeps every tab inside one capsule.
     */
    val isSearch: Boolean = false,
    val symbol: SfSymbol? = null,
    val symbolVector: ImageVector? = null,
)

@Composable
internal fun NavigationIcon(source: Drawable?, tint: Color?) {
    val resources = LocalContext.current.resources
    val tinted = remember(source, tint, resources) {
        if (tint == null || source == null) null
        else if (source is GlassSidebarIcon) GlassSidebarIcon(tint.toArgb())
        else source.constantState?.newDrawable(resources)?.mutate()?.apply {
            state = source.state
            level = source.level
            alpha = source.alpha
            setLayoutDirection(source.layoutDirection)
            setTint(tint.toArgb())
        }
    }
    // An icon without constant state can still be colored without mutating the host drawable.
    val tintLayer = remember(source, tint, tinted) {
        if (tinted == null && source != null && tint != null) Paint().apply {
            colorFilter = PorterDuffColorFilter(tint.toArgb(), PorterDuff.Mode.SRC_IN)
        } else null
    }
    val originalBounds = remember(source) { Rect() }
    Canvas(Modifier.size(24.dp)) {
        (tinted ?: source)?.let { icon ->
            val canvas = drawContext.canvas.nativeCanvas
            val save = if (tintLayer == null) canvas.save() else
                canvas.saveLayer(0f, 0f, size.width, size.height, tintLayer)
            if (icon === source) icon.copyBounds(originalBounds)
            try {
                icon.setBounds(0, 0, size.width.toInt(), size.height.toInt())
                icon.draw(canvas)
            } finally {
                if (icon === source) icon.bounds = originalBounds
                canvas.restoreToCount(save)
            }
        }
    }
}
