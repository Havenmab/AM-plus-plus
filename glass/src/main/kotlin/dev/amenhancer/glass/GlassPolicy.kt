package dev.amenhancer.glass

import dev.amenhancer.module.model.EnhancementDefaults
import io.github.neoruaa.glasmio.ui.NavigationBarSurfaceHeight
import kotlin.math.roundToInt

/** Host layout form carrying the verified liquid-glass seams. Both forms share one build whitelist. */
enum class GlassHostForm { PhoneStacked, TabletDualPane }

/**
 * Capsule geometry per host form. Defaults match the accepted phone capsule.
 * Fork reference for a future tablet variant: sw640dp ships native
 * miniplayer_height=59dp / mini_player_thumbnail_height=41dp (phone 67/64, 48).
 */
data class GlassGeometry(
    val navHeightDp: Int = GlassPolicy.NAV_HEIGHT_DP,
    val miniHeightDp: Int = 43,
    val horizontalDp: Int = 16,
    val gapDp: Int = 8,
    /** Side-by-side forms put the mini capsule beside the nav capsule in one row. */
    val sideBySide: Boolean = false,
) {
    fun navFrameHeightPx(density: Float, bottomGapDp: Int): Int =
        ((navHeightDp + bottomGapDp) * density).roundToInt()

    companion object {
        val Phone = GlassGeometry()
        /** Tablet dual-pane row: both capsules share one 56dp row (2026-09-22 sketch). */
        val Tablet = GlassGeometry(navHeightDp = 56, miniHeightDp = 56, sideBySide = true)
    }
}

/** Android-free invariants used by both the host bridge and regression tests. */
object GlassPolicy {
    val NAV_HEIGHT_DP = NavigationBarSurfaceHeight.value.roundToInt()
    /** Custom-content tablet surface height relative to the native top tab anchor. */
    const val TABLET_NAV_HEIGHT_FRACTION = 0.92f
    /**
     * AM++: content-hugging tablet cells. A labelled tab's cell is its measured label plus this
     * much padding per side, which lets the capsule wrap its content instead of filling the
     * anchor. Adjacent labels then sit 2 x 18dp = 36dp apart. Measured against the screenshot the
     * user compared: label gap divided by glyph height is 97.7px / 33.8px = 2.89 here versus
     * 90px / 39px = 2.31 there, i.e. ~45dp of gap where ~36dp is wanted, so the 2.3 target lands
     * at 2 x 18dp. The bar height and the glyph are already right, so the gap is the only lever.
     */
    const val TABLET_TAB_PADDING_DP = 18f
    /**
     * AM++: an icon-only tab (the reference's search magnifier) has no label to pad, so it takes
     * this much per side and hugs its 24dp glyph: 24 + 2 x 6 = 36dp, a tight capsule around the
     * icon instead of the ~67dp a two-character label now occupies.
     */
    const val TABLET_ICON_TAB_PADDING_DP = 6f
    /**
     * The tab row's own inset inside the capsule. Shared by the row's layout and the tablet
     * capsule's content-derived width so the two cannot drift apart. Unchanged at 4dp.
     */
    const val TAB_ROW_INSET_DP = 4f
    const val MINI_HEIGHT_DP = 43
    const val HORIZONTAL_DP = 16
    const val GAP_DP = 8
    const val BOTTOM_DP = EnhancementDefaults.GLASS_BOTTOM_DP
    /** Bottom fade shared by the navigation strip: blur radius and wash-out strength. */
    const val BOTTOM_SCRIM_BLUR_DP = 12f
    const val BOTTOM_SCRIM_WASH_ALPHA = 0.75f
    /** Gradient samples per fade; more stops approximate the smooth curve more closely. */
    const val BOTTOM_SCRIM_STOPS = 9
    /** Backdrop blur shared by the navigation bar and the mini-player panel. */
    const val PANEL_BLUR_DP = EnhancementDefaults.GLASS_PANEL_BLUR_DP

    fun supports(sdk: Int, verifiedHost: Boolean, tablet: Boolean) =
        !tablet && supports(sdk, verifiedHost, GlassHostForm.PhoneStacked)

    /** Both host forms share the same verified seam whitelist per build. */
    fun supports(sdk: Int, verifiedHost: Boolean, form: GlassHostForm): Boolean =
        sdk >= 33 && verifiedHost

    fun selectedIndex(ids: List<Int>, selectedId: Int): Int? = ids.indexOf(selectedId).takeIf { it >= 0 }

    /**
     * [bottomGapDp] is the lift under the capsule: how far the bar sits above the screen edge.
     *
     * [collapse] interpolates the bar's stack between its expanded and collapsed heights, where
     * the stack is the mini player, the gap and the capsule measured from the top of the mini
     * player down to the bottom of the capsule. Because the peek height *is* that stack, driving
     * it with the collapse progress is what makes the mini player descend into the collapsed row
     * without any separate lift term.
     */
    fun occupiedHeight(
        density: Float,
        bottomInset: Int,
        miniVisible: Boolean,
        bottomGapDp: Int = BOTTOM_DP,
        geometry: GlassGeometry = GlassGeometry.Phone,
        collapse: Float = 0f,
    ): Int {
        val navFramePx = geometry.navFrameHeightPx(density, bottomGapDp)
        val expandedStackPx = navFramePx + if (miniVisible && !geometry.sideBySide) {
            (geometry.miniHeightDp * density).roundToInt() + (geometry.gapDp * density).roundToInt()
        } else 0
        // The native frame and its bar are rounded separately. The collapsed peek uses the
        // resulting bottom gap and the same rounded height as the two buttons and mini player.
        val navHeightPx = (geometry.navHeightDp * density).roundToInt()
        val collapsedStackPx = navFramePx - navHeightPx + (GlassBarCollapsePolicy.ROW_DP * density).roundToInt()
        val stackPx = GlassBarCollapsePolicy.lerp(
            expandedStackPx.toFloat(),
            collapsedStackPx.toFloat(),
            GlassBarCollapsePolicy.progress(collapse),
        )
        return stackPx.toInt() + bottomInset
    }
}
