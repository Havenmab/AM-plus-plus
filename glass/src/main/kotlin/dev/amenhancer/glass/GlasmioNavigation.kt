package dev.amenhancer.glass

import android.graphics.drawable.Drawable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.core.glasmioColorScheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.render.drawBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur
import io.github.neoruaa.glasmio.glass.render.effects.lens
import io.github.neoruaa.glasmio.glass.render.effects.vibrancy
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBar
import io.github.neoruaa.glasmio.ui.GlasmioTabBar
import io.github.neoruaa.glasmio.ui.GlasmioTabItem
import com.kyant.backdrop.Backdrop

/**
 * Glasmio renderer for the navigation surfaces. Host capture, selection policy, and geometry
 * remain owned by AM++; this layer only translates them into Glasmio's Compose API.
 */
@Composable
internal fun GlasmioGlassNavigation(
    tabs: List<GlassTab>,
    selectedId: Int,
    accent: Color,
    foreground: Color,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    panelHeight: Dp,
    panelBlur: Dp,
    style: GlassNavigationStyle,
    drawerDescription: String,
    onDrawer: (() -> Unit)?,
    collapseProgress: (() -> Float)?,
    onExpandRequest: (() -> Unit)?,
    collapseReboundScale: Float,
    expandReboundScale: Float,
    adaptiveForeground: Boolean,
    drawerIcon: Drawable?,
) {
    if (tabs.size < 2) return
    val selected = tabs.firstOrNull { it.id == selectedId } ?: return
    if (style == GlassNavigationStyle.TabletLabels && tabs.lastOrNull()?.isSearch != true) {
        LegacyGlassNavigation(
            tabs = tabs,
            selectedId = selectedId,
            accent = accent,
            foreground = foreground,
            backdrop = backdrop,
            onSelect = onSelect,
            panelHeight = panelHeight,
            panelBlur = panelBlur,
            style = style,
            drawerIcon = drawerIcon,
            drawerDescription = drawerDescription,
            onDrawer = onDrawer,
            collapseProgress = collapseProgress,
            onExpandRequest = onExpandRequest,
            collapseReboundScale = collapseReboundScale,
            expandReboundScale = expandReboundScale,
            adaptiveForeground = adaptiveForeground,
        )
        return
    }
    val adapter = remember(backdrop) { GlasmioBackdropAdapter(backdrop) }
    val items = remember(tabs) {
        tabs.map { tab ->
            GlasmioTabItem(tab.id, tab.title, tab.symbol(), tab.title)
        }
    }
    val liveProgress: State<Float> = remember(collapseProgress) {
        derivedStateOf { collapseProgress?.invoke()?.coerceIn(0f, 1f) ?: 0f }
    }
    val search = items.lastOrNull().takeIf { tabs.lastOrNull()?.isSearch == true }
    val dark = foreground == Color.White
    var rejectedSelection by remember(tabs, selectedId) { mutableIntStateOf(0) }
    val canSelect: (Int) -> Unit = { id ->
        val tab = tabs.firstOrNull { it.id == id }
        if (tab == null || !tab.enabled || onSelect(id) != id) rejectedSelection++
    }

    GlasmioTheme(
        isDark = dark,
        colorScheme = glasmioColorScheme(dark, accent),
        colors = defaultGlassColors(dark, accent).copy(content = foreground),
        appearance = GlassAppearance(adaptiveColorScheme = adaptiveForeground),
    ) {
        GlasmioBackdropProvider(adapter) {
            key(rejectedSelection) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (style == GlassNavigationStyle.TabletLabels) {
                        val tabItems = if (search == null) items else items.dropLast(1)
                        GlasmioTabBar(
                            items = tabItems,
                            selectedKey = selected.id,
                            onSelected = canSelect,
                            onSearchClick = { search?.key?.let(canSelect) },
                            searchKey = search?.key ?: Int.MIN_VALUE,
                            modifier = Modifier,
                            searchLabel = search?.label ?: "Search",
                            onSidebarToggle = onDrawer,
                            sidebarToggleLabel = drawerDescription,
                            backdrop = adapter,
                        )
                    } else {
                        GlasmioNavigationBar(
                            items = items,
                            selectedKey = selected.id,
                            onSelected = canSelect,
                            onExpand = { onExpandRequest?.invoke() },
                            compactProgress = liveProgress,
                            compactSize = 48.dp,
                            compactItem = search,
                            modifier = Modifier.fillMaxWidth().height(panelHeight),
                            backdrop = adapter,
                        )
                    }
                }
            }
        }
    }
}

private fun GlassTab.symbol(): SfSymbol {
    if (isSearch) return SfSymbol.Search
    val normalized = title.lowercase()
    return when {
        "home" in normalized || "listen" in normalized || "现在就听" in title || "立即聆听" in title -> SfSymbol.House
        "new" in normalized || "新" in title || "最新" in title -> SfSymbol.Sparkles
        "radio" in normalized || "电台" in title -> SfSymbol.RadioWaves
        "browse" in normalized || "发现" in title || "浏览" in title -> SfSymbol.Safari
        "library" in normalized || "资料库" in title || "音乐库" in title -> SfSymbol.MusicNoteList
        "主页" in title -> SfSymbol.House
        "playlist" in normalized || "播放列表" in title -> SfSymbol.MusicNoteList
        else -> SfSymbol.MusicNote
    }
}

@Composable
fun Modifier.glasmioNavigationMaterial(
    backdrop: Backdrop,
    shape: Shape,
    surfaceColor: Color,
    blurRadius: Dp,
    lensRadius: Dp,
    pressProgress: Float = 0f,
): Modifier {
    val adapter = remember(backdrop) { GlasmioBackdropAdapter(backdrop) }
    return drawBackdrop(
        backdrop = adapter,
        shape = { shape },
        effects = {
            vibrancy()
            blur(blurRadius.toPx())
            val edge = minOf(lensRadius.toPx(), size.minDimension * 0.375f)
            lens(edge, edge)
        },
        onDrawSurface = { drawRect(surfaceColor) },
        layerBlock = {
            val scale = 1f + 4.dp.toPx() / size.height.coerceAtLeast(1f) * pressProgress
            scaleX = scale
            scaleY = scale
        },
    )
}
