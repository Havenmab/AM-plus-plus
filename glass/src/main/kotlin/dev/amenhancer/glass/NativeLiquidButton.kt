package dev.amenhancer.glass

import android.os.Build
import android.view.MotionEvent
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.GlassPressHighlight
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.GlassSurfaceStyle
import io.github.neoruaa.glasmio.glass.InteractiveHighlight
import io.github.neoruaa.glasmio.glass.applyGlassDragScale
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.launch

class NativeButtonInput {
    internal var receiver: ((Int, Float, Float) -> Unit)? = null
    fun event(action: Int, x: Float, y: Float) { receiver?.invoke(action, x, y) }
}

/** Glasmio material behind the native mini player. The host owns its content and touch stream. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
fun NativeLiquidButton(
    backdrop: Backdrop,
    input: NativeButtonInput,
    expansion: Float = 0f,
    panelBlur: Dp = GlassPolicy.PANEL_BLUR_DP.dp,
    miniHeightDp: Int = GlassPolicy.MINI_HEIGHT_DP,
    sampleForeground: Boolean = true,
    /** Opt-in: receives the material foreground, or null before a sample and while expanded. */
    onForegroundColor: ((Color?) -> Unit)? = null,
    transformContent: (Float, Float, Float, Float) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val colors = remember(isDark) { defaultGlassColors(isDark) }
    val glasmioBackdrop = remember(backdrop) { GlasmioBackdropAdapter(backdrop) }
    val capsuleShape = GlassCollapseShapes.capsule(false)
    val shape = remember(expansion, capsuleShape, miniHeightDp) {
        if (expansion == 0f) capsuleShape else RoundedCornerShape(lerp(miniHeightDp / 2f, 24f, expansion).dp)
    }
    val frostRadius = panelBlur.takeIf { it != GlassPolicy.PANEL_BLUR_DP.dp }

    // Sample the finished glass only while native mini text is visible over the material.
    val contrast = rememberGlassTextContrast(onForegroundColor != null && expansion == 0f)
    val exportedMaterial = if (sampleForeground && contrast != null) rememberLayerBackdrop() else null
    val foreground = contrast?.foreground
    val latestForegroundSink = rememberUpdatedState(onForegroundColor)
    LaunchedEffect(contrast, foreground) { latestForegroundSink.value?.invoke(foreground) }

    val scope = rememberCoroutineScope()
    val highlight = remember(scope) { InteractiveHighlight(scope) }
    var pressOrigin by remember { mutableStateOf(Offset.Zero) }
    val drag = remember { Animatable(Offset.Zero, Offset.VectorConverter, Offset.VisibilityThreshold) }
    val transitioning = expansion > 0f
    val latestTransitioning = rememberUpdatedState(transitioning)
    val latestTransform = rememberUpdatedState(transformContent)
    LaunchedEffect(transitioning) {
        if (transitioning) {
            highlight.cancelPress()
            drag.snapTo(Offset.Zero)
        }
    }
    DisposableEffect(input, highlight) {
        input.receiver = { action, x, y ->
            val position = Offset(x, y)
            if (!latestTransitioning.value) when (action) {
                MotionEvent.ACTION_DOWN -> {
                    pressOrigin = position
                    scope.launch { drag.snapTo(Offset.Zero) }
                    highlight.startPress(position)
                }
                MotionEvent.ACTION_MOVE -> {
                    val offset = position - pressOrigin
                    scope.launch { drag.snapTo(offset) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    highlight.endPress()
                    scope.launch { drag.animateTo(Offset.Zero, spring(0.5f, 300f, Offset.VisibilityThreshold)) }
                }
            }
        }
        onDispose {
            input.receiver = null
            latestTransform.value(1f, 1f, 0f, 0f)
        }
    }

    var surfaceSize by remember { mutableStateOf(Size.Zero) }
    val press = remember(highlight) {
        {
            val point = pressOrigin + drag.value
            GlassPressHighlight(
                progress = highlight.pressProgress,
                position = Offset(
                    point.x / surfaceSize.width.coerceAtLeast(1f),
                    point.y / surfaceSize.height.coerceAtLeast(1f),
                ),
                glowProgress = highlight.glowProgress,
                dissipationProgress = highlight.dissipationProgress,
            )
        }
    }
    CompositionLocalProvider(LocalGlassColors provides colors) {
        // Keep the transform outside the material so its backdrop coordinates move with it.
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val progress = highlight.pressProgress
                val offset = drag.value
                if (size.width > 0f && size.height > 0f) {
                    applyGlassDragScale(progress, offset, nativeButtonLift = true)
                    latestTransform.value(scaleX, scaleY, translationX, translationY)
                }
            }.sampleGlassMaterial(exportedMaterial, contrast?.sampleMaterial),
        ) {
            GlassSurface(
                modifier = Modifier.fillMaxSize().onSizeChanged {
                    surfaceSize = Size(it.width.toFloat(), it.height.toFloat())
                },
                backdrop = glasmioBackdrop,
                shape = shape,
                style = GlassSurfaceStyle.Navigation,
                frostRadius = frostRadius,
                exportedBackdrop = exportedMaterial,
                pressHighlight = press,
                cancelPressFeedback = transitioning,
            ) {}
        }
    }
}
