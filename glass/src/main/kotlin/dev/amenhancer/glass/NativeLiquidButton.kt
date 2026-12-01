package dev.amenhancer.glass

import android.view.MotionEvent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.util.fastCoerceAtMost
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.shapes.Capsule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.glass.render.BackdropLuminance
import io.github.neoruaa.glasmio.glass.render.drawBackdrop as glasmioDrawBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur as glasmioBlur
import io.github.neoruaa.glasmio.glass.render.effects.lens as glasmioLens
import io.github.neoruaa.glasmio.glass.render.effects.vibrancy as glasmioVibrancy
import io.github.neoruaa.glasmio.glass.render.rememberBackdropLuminance
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

class NativeButtonInput {
    internal var receiver: ((Int, Float, Float) -> Unit)? = null
    fun event(action: Int, x: Float, y: Float) { receiver?.invoke(action, x, y) }
}

/** Bottom-tabs panel material with LiquidButton motion; native content and touch ownership. */
@Suppress("UNUSED_PARAMETER") // Glasmio owns clipping and does not expose the old expanded backing size.
@Composable
fun NativeLiquidButton(
    backdrop: Backdrop,
    input: NativeButtonInput,
    expansion: Float = 0f,
    panelBlur: Dp = GlassPolicy.PANEL_BLUR_DP.dp,
    /** Let an opted-in host avoid a second offscreen layer just for clipping. */
    autoClip: Boolean = false,
    miniHeightDp: Int = GlassPolicy.MINI_HEIGHT_DP,
    /** Expanded material bounds for a size-animating host; native content keeps its own size. */
    minLayerSize: IntSize = IntSize.Zero,
    capsuleShape: Shape = Capsule(),
    /** Opt-in: receives the material foreground, or null before a sample and while expanded. */
    onForegroundColor: ((Color?) -> Unit)? = null,
    transformContent: (Float, Float, Float, Float) -> Unit,
) {
    val containerColor = if (isSystemInDarkTheme()) Color(0xFF121212).copy(alpha = 0.2f)
        else Color(0xFFFAFAFA).copy(alpha = 0.2f)
    val scope = rememberCoroutineScope()
    val highlight = remember(scope) { InteractiveHighlight(scope) }
    // Mini text reverts with the capsule; re-enabling the sampler re-applies the same choice.
    val sampling = onForegroundColor != null && expansion == 0f
    val backdropLuminance = if (sampling) rememberBackdropLuminance() else null
    var sampledForeground by remember(backdropLuminance) { mutableStateOf<Color?>(null) }
    val latestForegroundSink = rememberUpdatedState(onForegroundColor)
    LaunchedEffect(sampling, backdropLuminance?.value) {
        val luminance = backdropLuminance?.value
        sampledForeground = if (!sampling || luminance == null) null else {
            val boundary = when (sampledForeground) {
                Color.Black -> .16f
                Color.White -> .20f
                else -> .18f
            }
            if (luminance >= boundary) Color.Black else Color.White
        }
        latestForegroundSink.value?.invoke(sampledForeground)
    }
    DisposableEffect(input, highlight) {
        input.receiver = { action, x, y ->
            when (action) {
                MotionEvent.ACTION_DOWN -> highlight.pressAt(Offset(x, y))
                MotionEvent.ACTION_MOVE -> highlight.moveTo(Offset(x, y))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> highlight.releasePress()
            }
        }
        onDispose { input.receiver = null; transformContent(1f, 1f, 0f, 0f) }
    }
    val glasmioBackdrop = remember(backdrop) { GlasmioBackdropAdapter(backdrop) }
    Box(
        Modifier.fillMaxSize().glasmioDrawBackdrop(
            backdrop = glasmioBackdrop,
            shape = { if (expansion == 0f) capsuleShape else RoundedCornerShape(lerp(miniHeightDp / 2f, 24f, expansion).dp) },
            effects = {
                glasmioVibrancy()
                glasmioBlur(panelBlur.toPx())
                val refraction = minOf(24f.dp.toPx(), size.minDimension * 0.375f)
                glasmioLens(refraction, refraction)
            },
            onDrawSurface = { drawRect(containerColor) },
            luminanceState = backdropLuminance,
            layerBlock = {
                val width = size.width
                val height = size.height
                if (width > 0f && height > 0f) {
                    val progress = highlight.pressProgress
                    val scale = lerp(1f, 1f + 4f.dp.toPx() / height, progress)
                    val maxOffset = size.minDimension
                    val offset = highlight.offset
                    translationX = maxOffset * tanh(0.05f * offset.x / maxOffset)
                    translationY = maxOffset * tanh(0.05f * offset.y / maxOffset)
                    val maxDragScale = 4f.dp.toPx() / height
                    val angle = atan2(offset.y, offset.x)
                    scaleX = scale + maxDragScale * abs(cos(angle) * offset.x / size.maxDimension) * (width / height).fastCoerceAtMost(1f)
                    scaleY = scale + maxDragScale * abs(sin(angle) * offset.y / size.maxDimension) * (height / width).fastCoerceAtMost(1f)
                    transformContent(scaleX, scaleY, translationX, translationY)
                }
            },
        ).then(highlight.modifier),
    )
}
