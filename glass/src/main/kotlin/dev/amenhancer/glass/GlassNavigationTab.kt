/*
 * Derived from AndroidLiquidGlass, commit 65ab177e90e5c1d8c62e70cf7755841982da65f6,
 * Apache License 2.0. AM++ adds weighted tablet cells and the selection scale.
 * See THIRD_PARTY_NOTICES.md.
 */

package dev.amenhancer.glass

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal val LocalNavigationTabScale =
    staticCompositionLocalOf { { 1f } }

@Composable
internal fun RowScope.GlassNavigationTab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape,
    /**
     * The cell's share of the row. Equal-width cells use 1f. Tablet top bar weights
     * come from [GlassTabGeometry.cellWeight] so the row can hug its labels.
     */
    weight: Float = 1f,
    content: @Composable ColumnScope.() -> Unit
) {
    val scale = LocalNavigationTabScale.current
    Column(
        modifier
            .clip(shape)
            .clickable(
                interactionSource = null,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
            .fillMaxHeight()
            .weight(weight)
            .graphicsLayer {
                val scale = scale()
                scaleX = scale
                scaleY = scale
            },
        verticalArrangement = Arrangement.spacedBy(2f.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}
