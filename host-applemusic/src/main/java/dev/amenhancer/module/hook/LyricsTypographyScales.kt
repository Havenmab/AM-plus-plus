package dev.amenhancer.module.hook

import dev.amenhancer.module.config.TargetConfigClient

/**
 * Player-row typography factors for the host's own lyric views (tablet dual pane and the beta
 * pane). Upstream owns lyric typography now: the rows are sized from
 * [dev.amenhancer.module.model.LyricsTypographyOverrides], so these factors only translate the
 * user's offsets into a multiplier around the nominal lyric sizes and stay exactly 1.0 at the
 * neutral 0/0 the component ships with.
 */
internal object LyricsTypographyScales {

    /** Nominal size the offset is relative to; only the ratio matters. */
    private const val NOMINAL_TEXT_SP = 28f
    private const val NOMINAL_LINE_SPACING_DP = 34f

    fun current(): Pair<Float, Float> = runCatching {
        val typography = TargetConfigClient.currentSettings().lyricsTypography
        val font = (NOMINAL_TEXT_SP + typography.textSizeOffsetSp) / NOMINAL_TEXT_SP
        val spacing = (NOMINAL_LINE_SPACING_DP + typography.lineSpacingOffsetDp) / NOMINAL_LINE_SPACING_DP
        font.coerceIn(0.5f, 2f) to spacing.coerceIn(0.5f, 2f)
    }.getOrDefault(1f to 1f)
}
