package dev.amenhancer.glass

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.drawBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur
import io.github.neoruaa.glasmio.glass.render.effects.lens
import io.github.neoruaa.glasmio.glass.render.effects.vibrancy

fun Modifier.glasmioNavigationMaterial(
    backdrop: Backdrop,
    shape: Shape,
    surfaceColor: Color,
    blurRadius: Dp,
    lensRadius: Dp,
    pressProgress: (() -> Float)? = null,
): Modifier = drawBackdrop(
    backdrop = backdrop,
    shape = { shape },
    samplingScale = { _, _ -> .5f },
    effects = {
        vibrancy()
        blur(blurRadius.toPx())
        val edge = minOf(lensRadius.toPx(), size.minDimension * .375f)
        lens(edge, edge)
    },
    onDrawSurface = { drawRect(surfaceColor) },
    layerBlock = pressProgress?.let { readPress ->
        {
            val scale = 1f + 4.dp.toPx() / size.height.coerceAtLeast(1f) * readPress()
            scaleX = scale
            scaleY = scale
        }
    },
)
