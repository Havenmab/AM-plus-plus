package dev.amenhancer.glass

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.GlassSurfaceStyle
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import io.github.neoruaa.glasmio.icons.GlasmioIconResolver
import io.github.neoruaa.glasmio.icons.LocalGlasmioIconResolver
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBar
import io.github.neoruaa.glasmio.ui.GlasmioTabItem
import io.github.neoruaa.glasmio.ui.NavigationBarSurfaceHeight
import kotlin.math.roundToInt

/** Adapts Glasmio's bottom bar to the host's existing inline mini-player row. */
@Composable
fun PhoneGlassNavigation(
    tabs: List<GlassTab>,
    selectedId: Int,
    accent: Color,
    foreground: Color,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    panelHeight: Dp,
    panelBlur: Dp,
    collapseProgress: (() -> Float)? = null,
    onExpandRequest: (() -> Unit)? = null,
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
    adaptiveForeground: Boolean = true,
) {
    val selectedTab = tabs.firstOrNull { it.id == selectedId } ?: return
    if (tabs.size < 2) return
    val density = LocalDensity.current.density
    val search = tabs.last().takeIf { it.isSearch && tabs.size > 2 && collapseProgress != null }
    val compactHome = if (search?.id == selectedId) {
        tabs.firstOrNull { it.enabled && it.symbol == SfSymbol.HouseFilled }
    } else null
    val latestProgress = rememberUpdatedState(collapseProgress)
    val progress = remember { derivedStateOf { latestProgress.value?.invoke() ?: 0f } }
    val showSearch by remember {
        derivedStateOf { GlassBarCollapsePolicy.searchAlpha(progress.value) > .001f }
    }
    val searchInteractive by remember {
        derivedStateOf { GlassBarCollapsePolicy.searchInteractive(progress.value) }
    }
    val compact by remember {
        derivedStateOf { !GlassBarCollapsePolicy.expandedInteractive(progress.value) }
    }
    val colors = remember(foreground, accent) {
        defaultGlassColors(isDark = foreground.luminance() >= .5f, accent = accent).copy(content = foreground)
    }
    val appearance = LocalGlassAppearance.current.copy(adaptiveColorScheme = adaptiveForeground)
    val nativeItems = remember(tabs) {
        if (tabs.all { it.enabled && it.symbol != null } &&
            tabs.mapNotNull(GlassTab::symbol).distinct().size == tabs.size) {
            tabs.map { GlasmioTabItem(it.id, it.title, checkNotNull(it.symbol)) }
        } else null
    }
    val iconFallback = LocalGlasmioIconResolver.current
    val icons = remember(tabs, iconFallback) {
        val hostVectors = tabs.mapNotNull { tab ->
            tab.symbol?.systemName?.let { name -> tab.symbolVector?.let { name to it } }
        }.toMap()
        GlasmioIconResolver { name -> hostVectors[name] ?: iconFallback.resolve(name) }
    }

    CompositionLocalProvider(LocalGlassColors provides colors, LocalGlassAppearance provides appearance) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(panelHeight)) {
            val rowWidth = constraints.maxWidth
            val rowHeight = constraints.maxHeight
            if (rowWidth <= 1 || rowHeight <= 1) return@BoxWithConstraints
            val compactSize = GlassBarCollapsePolicy.CONTROL_DP.dp
            val controls = remember(rowWidth, rowHeight, density, tabs.size, collapseReboundScale, expandReboundScale) {
                derivedStateOf {
                    GlassBarCollapseLayout.controls(
                        rowWidth.toFloat(), rowHeight.toFloat(), density, tabs.size, progress.value,
                        collapseReboundScale, expandReboundScale,
                    )
                }
            }
            if (nativeItems != null) {
                var rejectedSelection by remember(tabs) { mutableIntStateOf(0) }
                GlasmioIconProvider(resolver = icons) {
                    key(nativeItems, rejectedSelection) {
                        GlasmioNavigationBar(
                            items = nativeItems,
                            selectedKey = selectedId,
                            onSelected = { if (onSelect(it) != it) rejectedSelection++ },
                            onExpand = { onExpandRequest?.invoke() },
                            compactProgress = progress,
                            compactSize = compactSize,
                            compactItem = nativeItems.firstOrNull { it.key == compactHome?.id },
                            backdrop = backdrop,
                            modifier = Modifier.fillMaxWidth().nativePhoneBarFrame(
                                rowHeight = rowHeight,
                                compactSize = compactSize,
                                readProgress = { progress.value },
                                readControls = { controls.value },
                            ),
                        )
                    }
                }
            } else {
                // The published bar only has SF symbol slots and no individual disabled state.
                PhoneNavigationMenu(
                    tabs, selectedTab, compactHome, backdrop, panelBlur, compact, onSelect, onExpandRequest,
                    Modifier.align(Alignment.TopStart).controlFrame(
                        readWidth = { controls.value.capsuleWidth }, readControls = { controls.value },
                    ),
                )
            }
            if (search != null && showSearch) {
                val selected = search.id == selectedId
                val frame = Modifier.align(Alignment.TopEnd)
                    .controlFrame(readWidth = { controls.value.searchWidth }, readControls = { controls.value })
                    .graphicsLayer { alpha = GlassBarCollapsePolicy.searchAlpha(progress.value) }
                val icon: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {
                    val searchColors = LocalGlassColors.current
                    val tint = if (selected) searchColors.accent else searchColors.content
                    if (search.icon != null) NavigationIcon(search.icon, tint)
                    else GlasmioIconProvider(resolver = icons) { SfIcon(SfSymbol.Search, null, tint = tint) }
                }
                if (search.enabled && searchInteractive) {
                    GlasmioIconButton(
                        onClick = { onSelect(search.id) },
                        backdrop = backdrop,
                        style = GlassSurfaceStyle.Navigation,
                        nativeNavigationFlex = true,
                        size = compactSize,
                        modifier = frame.semantics { contentDescription = search.title; this.selected = selected },
                        content = icon,
                    )
                } else {
                    GlassSurface(
                        modifier = frame, backdrop = backdrop, shape = CircleShape,
                        style = GlassSurfaceStyle.Navigation, navigationSurfaceAlphaMultiplier = 1.25f,
                        content = icon,
                    )
                }
            }
        }
    }
}

/**
 * Anchor Glasmio's centered morph to the host row so both side controls share the
 * native mini's edges. At rest the phone row preserves Glasmio's measured proportions.
 */
private fun Modifier.nativePhoneBarFrame(
    rowHeight: Int,
    compactSize: Dp,
    readProgress: () -> Float,
    readControls: () -> GlassBarControls,
): Modifier = layout { measurable, constraints ->
    val sourceHeight = NavigationBarSurfaceHeight.roundToPx()
    val direction = if (layoutDirection == LayoutDirection.Ltr) 1f else -1f
    val child = measurable.measure(Constraints.fixed(constraints.maxWidth, sourceHeight))
    layout(child.width, rowHeight) {
        child.placeWithLayer(0, 0) {
            val controls = readControls()
            val progress = readProgress()
            val compactPx = compactSize.toPx()
            val expandedPx = NavigationBarSurfaceHeight.toPx()
            val sourceWidth = GlassBarCollapsePolicy.lerp(size.width, compactPx, progress).coerceAtLeast(1f)
            val visualHeight = GlassBarCollapsePolicy.lerp(expandedPx, compactPx, progress)
            val inset = (expandedPx - compactPx) / 2f * progress
            val layoutHeight = GlassBarCollapsePolicy.lerp(expandedPx, compactPx, GlassBarCollapsePolicy.progress(progress))
                .roundToInt()
            val centeredTop = Alignment.CenterVertically.align(layoutHeight, sourceHeight)
            val centerOffset = centeredTop - (sourceHeight - layoutHeight) / 2f
            transformOrigin = TransformOrigin(if (direction > 0f) 0f else 1f, .5f)
            scaleX = controls.capsuleWidth.coerceAtLeast(1f) / sourceWidth
            scaleY = if (progress == 0f) rowHeight.toFloat() / sourceHeight
            else controls.height / visualHeight.coerceAtLeast(1f)
            translationX = -direction * inset * scaleX
            translationY = controls.top + (controls.height - size.height) / 2f - centerOffset * scaleY
        }
    }
}

private fun Modifier.controlFrame(
    readWidth: () -> Float,
    readControls: () -> GlassBarControls,
): Modifier = layout { measurable, _ ->
    val controls = readControls()
    val child = measurable.measure(Constraints.fixed(
        readWidth().roundToInt().coerceAtLeast(1), controls.height.roundToInt().coerceAtLeast(1),
    ))
    layout(child.width, child.height) { child.placeRelative(0, 0) }
}.graphicsLayer { translationY = readControls().top }

@Composable
private fun PhoneNavigationMenu(
    tabs: List<GlassTab>,
    selected: GlassTab,
    compactHome: GlassTab?,
    backdrop: Backdrop,
    panelBlur: Dp,
    compact: Boolean,
    onSelect: (Int) -> Int,
    onExpand: (() -> Unit)?,
    modifier: Modifier,
) {
    GlassSurface(
        modifier = modifier,
        backdrop = backdrop,
        shape = Capsule(),
        style = GlassSurfaceStyle.Navigation,
        frostRadius = panelBlur.takeUnless { it == GlassPolicy.PANEL_BLUR_DP.dp },
        onClick = onExpand.takeIf { compact },
    ) {
        val colors = LocalGlassColors.current
        if (compact) {
            val glyph = compactHome ?: selected
            Box(Modifier.semantics { contentDescription = glyph.title }) {
                NavigationIcon(glyph.icon, if (compactHome != null) colors.content else colors.accent)
            }
        } else {
            Row(Modifier.fillMaxSize().padding(horizontal = 4.dp).selectableGroup()) {
                tabs.forEach { tab ->
                    val active = tab.id == selected.id
                    val tint = (if (active) colors.accent else colors.content).let {
                        if (tab.enabled) it else it.copy(alpha = .4f)
                    }
                    Box(
                        Modifier.weight(1f).fillMaxHeight().selectable(
                            selected = active,
                            enabled = tab.enabled,
                            interactionSource = null,
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(tab.id) },
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            NavigationIcon(tab.icon, tint)
                            BasicText(tab.title, style = TextStyle(color = tint, fontSize = 11.sp),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
