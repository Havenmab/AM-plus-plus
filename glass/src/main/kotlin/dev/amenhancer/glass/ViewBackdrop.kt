package dev.amenhancer.glass

import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import io.github.neoruaa.glasmio.glass.render.Backdrop
import kotlin.math.abs
import kotlin.math.roundToInt

/** Records the host page for Glasmio. The source must exclude the glass views sampling it. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class ViewBackdrop(
    private val source: View,
    private val onFailure: (Throwable) -> Unit,
    /** Return false without drawing when a compatible host recording is unavailable. */
    private val sourceRenderer: ((android.graphics.Canvas) -> Boolean)? = null,
    cacheBottomBand: Boolean = false,
) : Backdrop, AutoCloseable, ViewTreeObserver.OnPreDrawListener {
    private val node = RenderNode("AM++ content backdrop")
    private val bottomBand = if (cacheBottomBand) RenderNode("AM++ bottom backdrop").apply {
        setUseCompositingLayer(true, null)
    } else null
    private val sampleBounds = RectF()
    private var bottomBandTop = 0
    private val sourceToWindow = Matrix()
    private val targetToWindow = Matrix()
    private val windowToTarget = Matrix()
    private val rootMatrix = Matrix()
    private val windowToSource = Matrix()
    private val previousMatrix = FloatArray(9)
    private val matrixValues = FloatArray(9)
    private val location = IntArray(2)
    private val rootOrigin = FloatArray(2)
    private val targetMatrixValues = FloatArray(9).apply { this[8] = 1f }
    private val sourceObservers = LinkedHashSet<() -> Unit>()
    private var observerSnapshot = emptyList<() -> Unit>()
    private var observer: ViewTreeObserver? = null
    private var recording = false
    private var closed = false
    private var captureEnabled = true
    var ready: Boolean = false
        private set

    override val isCoordinatesDependent = true

    override fun observeSourceChanges(observer: () -> Unit): () -> Unit {
        if (!closed && sourceObservers.add(observer)) observerSnapshot = sourceObservers.toList()
        return {
            if (sourceObservers.remove(observer)) observerSnapshot = sourceObservers.toList()
        }
    }

    fun start() {
        check(!closed)
        if (observer != null) return
        observer = source.viewTreeObserver.also { it.addOnPreDrawListener(this) }
    }

    /** Suspend source recording while no backdrop consumer is visible. */
    fun setCaptureEnabled(enabled: Boolean): Boolean {
        if (closed || captureEnabled == enabled) return false
        captureEnabled = enabled
        if (enabled) {
            ready = false
            source.postInvalidateOnAnimation()
        }
        return enabled // The caller can defer this draw until the fresh capture.
    }

    override fun onPreDraw(): Boolean {
        if (closed || !captureEnabled || recording || !source.isAttachedToWindow || source.width == 0 || source.height == 0) return true
        try {
            check(source.isHardwareAccelerated) { "Hardware accelerated window required" }
            updateSourceMatrix()
            sourceToWindow.getValues(matrixValues)
            val moved = hasSignificantMatrixChange()
            if (!ready || source.isDirty || moved || node.width != source.width || node.height != source.height) {
                recording = true
                node.setPosition(0, 0, source.width, source.height)
                traceBackdrop("AM++/source/record") {
                    val canvas = node.beginRecording()
                    try {
                        drawWindowBackground(canvas)
                        if (sourceRenderer?.invoke(canvas) != true) source.draw(canvas)
                    } finally { node.endRecording(); recording = false }
                }
                bottomBand?.let(::updateBottomBand)
                matrixValues.copyInto(previousMatrix)
                ready = true
                observerSnapshot.forEach { it() }
            }
        } catch (error: Throwable) {
            recording = false
            close()
            // Never mutate the hierarchy inside traversal.
            source.post { onFailure(error) }
            return false // Do not expose a discarded background before the host restores its UI.
        }
        return true
    }

    private fun updateBottomBand(band: RenderNode) {
        val height = minOf(node.height, (BOTTOM_BAND_DP * source.resources.displayMetrics.density).roundToInt())
        val top = node.height - height
        val bufferWidth = (node.width + 1) / 2
        val bufferHeight = (height + 1) / 2
        if (band.hasDisplayList() && bottomBandTop == top && band.width == bufferWidth && band.height == bufferHeight) return

        bottomBandTop = top
        band.setPosition(0, 0, bufferWidth, bufferHeight)
        // HWUI propagates damage from the live child node into this compositing layer.
        // The band's display list only changes when its crop or buffer size changes.
        traceBackdrop("AM++/source/bottomBand") {
            val canvas = band.beginRecording()
            try {
                canvas.scale(.5f, .5f)
                canvas.translate(0f, -top.toFloat())
                canvas.drawRenderNode(node)
            } finally { band.endRecording() }
        }
    }

    // Compare with the last recorded matrix so subpixel movement accumulates
    // until it crosses the threshold; content changes still trigger a capture.
    private fun hasSignificantMatrixChange(): Boolean = matrixValues.indices.any { index ->
        if (index == Matrix.MTRANS_X || index == Matrix.MTRANS_Y) {
            val delta = abs(matrixValues[index] - previousMatrix[index])
            !delta.isFinite() || delta >= 0.5f
        } else {
            matrixValues[index] != previousMatrix[index]
        }
    }

    /** Transparent Compose scenes must include the window underneath them. Otherwise
     * blurred alpha blends over the still-sharp scene, defeating the blur. */
    private fun drawWindowBackground(canvas: android.graphics.Canvas) {
        val value = android.util.TypedValue()
        val resolved = source.context.theme.resolveAttribute(android.R.attr.colorBackground, value, true)
        val color = if (resolved && value.type in android.util.TypedValue.TYPE_FIRST_COLOR_INT..android.util.TypedValue.TYPE_LAST_COLOR_INT) value.data
            else if (source.resources.configuration.uiMode and 0x30 == 0x20) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        canvas.drawColor(color or 0xff000000.toInt())
        val background = source.rootView.background ?: return
        if (!sourceToWindow.invert(windowToSource)) return
        val count = canvas.save()
        try {
            canvas.concat(windowToSource)
            source.rootView.getLocationInWindow(location)
            canvas.translate(location[0].toFloat(), location[1].toFloat())
            background.draw(canvas)
        } finally { canvas.restoreToCount(count) }
    }

    private fun updateSourceMatrix() {
        sourceToWindow.reset()
        source.transformMatrixToGlobal(sourceToWindow)
        rootMatrix.reset()
        source.rootView.transformMatrixToGlobal(rootMatrix)
        rootOrigin.fill(0f)
        rootMatrix.mapPoints(rootOrigin)
        source.rootView.getLocationInWindow(location)
        sourceToWindow.postTranslate(location[0] - rootOrigin[0], location[1] - rootOrigin[1])
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        if (!ready || closed || coordinates == null || !coordinates.isAttached) return
        val origin = coordinates.localToWindow(Offset.Zero)
        val x = coordinates.localToWindow(Offset(1f, 0f)) - origin
        val y = coordinates.localToWindow(Offset(0f, 1f)) - origin
        targetMatrixValues[0] = x.x
        targetMatrixValues[1] = y.x
        targetMatrixValues[2] = origin.x
        targetMatrixValues[3] = x.y
        targetMatrixValues[4] = y.y
        targetMatrixValues[5] = origin.y
        targetToWindow.setValues(targetMatrixValues)
        if (!targetToWindow.invert(windowToTarget)) return
        // localToWindow already includes the consumer's press deformation.
        val canvas = drawContext.canvas.nativeCanvas
        check(canvas.isHardwareAccelerated) { "ViewBackdrop cannot render into a software canvas" }
        val save = canvas.save()
        try {
            canvas.concat(windowToTarget)
            canvas.concat(sourceToWindow)
            val band = bottomBand
            if (band != null && useBottomBand(coordinates, density)) {
                canvas.clipRect(0, bottomBandTop, node.width, node.height)
                canvas.translate(0f, bottomBandTop.toFloat())
                canvas.scale(2f, 2f)
                canvas.drawRenderNode(band)
            } else {
                canvas.drawRenderNode(node)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun useBottomBand(coordinates: LayoutCoordinates, density: Density): Boolean {
        if (bottomBandTop == 0) return true
        if (!sourceToWindow.invert(windowToSource)) return false
        sampleBounds.set(0f, 0f, coordinates.size.width.toFloat(), coordinates.size.height.toFloat())
        targetToWindow.mapRect(sampleBounds)
        windowToSource.mapRect(sampleBounds)
        // Glasmio's effect textures include blur and refraction pixels outside the control.
        return sampleBounds.top - EFFECT_PADDING_DP * density.density >= bottomBandTop
    }

    override fun close() {
        if (closed) return
        closed = true
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        observer = null
        sourceObservers.clear()
        observerSnapshot = emptyList()
        node.discardDisplayList()
        bottomBand?.discardDisplayList()
        ready = false
    }

    private companion object {
        const val BOTTOM_BAND_DP = 240f
        const val EFFECT_PADDING_DP = 64f
    }
}
