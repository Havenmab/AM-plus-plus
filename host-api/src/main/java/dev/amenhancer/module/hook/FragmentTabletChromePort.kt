package dev.amenhancer.module.hook

import android.graphics.Canvas
import android.view.View

/** Semantic native regions for the reference tablet session. Host IDs stay in the adapter. */
enum class TabletChromeRegion { NAVIGATION, NAVIGATION_MATERIAL, MINI, MINI_MATERIAL, BACKDROP, SHEET, PLAYER }

interface FragmentTabletChromePort {
    fun view(region: TabletChromeRegion): View?
    /** Draws the native page recording when the host has already produced a compatible one. */
    fun drawContentBackdrop(source: View, canvas: Canvas): Boolean = false
    fun replaceNavigation(ready: Boolean)
    fun replaceMini(ready: Boolean)
    fun playerLayers(frame: FragmentTabletGlassFrame, slide: Float)
    fun allowOverflow()
    fun transformMini(sx: Float, sy: Float, x: Float, y: Float)
    /** Replaces the native mini bottom spacing; system-bar insets and native artwork stay owned by AM. */
    fun setMiniBottomGap(gapPx: Int): Boolean
    fun opacity(view: View): Float
    fun navigationOpacity(): Float
    fun restore()
}
