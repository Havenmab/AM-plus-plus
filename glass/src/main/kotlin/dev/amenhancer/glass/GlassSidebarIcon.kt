package dev.amenhancer.glass

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Sidebar glyph from the accepted 7.0 tablet renderer. */
class GlassSidebarIcon(color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = STROKE_WIDTH
    }
    override fun draw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / DRAWABLE_SIZE, bounds.height() / DRAWABLE_SIZE)
        canvas.drawPath(outline, paint)
        canvas.restoreToCount(saved)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val DRAWABLE_SIZE = 24f
        private const val STROKE_WIDTH = 1.6f
        private val path = PathParser().parsePathString(
            "M5 4 H19 A2 2 0 0 1 21 6 V18 A2 2 0 0 1 19 20 H5 A2 2 0 0 1 3 18 V6 A2 2 0 0 1 5 4 Z M9 4 V20"
        )
        private val outline by lazy { path.toPath().asAndroidPath() }

        /** The same outline, fitted to Glasmio's 21 by 16 dp tablet action slot. */
        val tabBarVector: ImageVector by lazy {
            val viewportHeight = 16f + STROKE_WIDTH
            val viewportWidth = viewportHeight * 21f / 16f
            ImageVector.Builder("Sidebar", 21.dp, 16.dp, viewportWidth, viewportHeight)
                .addGroup(translationX = (viewportWidth - DRAWABLE_SIZE) / 2f,
                    translationY = (viewportHeight - DRAWABLE_SIZE) / 2f)
                .addPath(path.toNodes(), stroke = SolidColor(Color.Black), strokeLineWidth = STROKE_WIDTH)
                .build()
        }
    }
}
