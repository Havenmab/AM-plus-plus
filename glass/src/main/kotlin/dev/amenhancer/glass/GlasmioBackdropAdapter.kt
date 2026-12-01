package dev.amenhancer.glass

import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import com.kyant.backdrop.Backdrop

/** Bridges the existing host View capture into Glasmio's renderer-owned backdrop contract. */
internal class GlasmioBackdropAdapter(
    private val delegate: Backdrop,
) : io.github.neoruaa.glasmio.glass.render.Backdrop {
    override val isCoordinatesDependent: Boolean
        get() = delegate.isCoordinatesDependent

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        with(delegate) {
            this@drawBackdrop.drawBackdrop(density, coordinates, layerBlock)
        }
    }
}
