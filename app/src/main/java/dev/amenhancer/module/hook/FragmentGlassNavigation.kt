package dev.amenhancer.module.hook

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.shapes.Capsule
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.GlassSidebarIcon
import dev.amenhancer.glass.GlassTab
import dev.amenhancer.glass.glasmioNavigationMaterial
import dev.amenhancer.glass.huggedCapsuleWidth
import dev.amenhancer.module.i18n.ModuleText
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.GlassSurfaceStyle
import io.github.neoruaa.glasmio.glass.InteractiveHighlight
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.ProvideGlassMaterialContext
import io.github.neoruaa.glasmio.glass.render.rememberGlassMaterialContext
import io.github.neoruaa.glasmio.glass.render.sampleBackdropLuminance
import io.github.neoruaa.glasmio.icons.GlasmioIconResolver
import io.github.neoruaa.glasmio.icons.LocalGlasmioIconResolver
import io.github.neoruaa.glasmio.icons.LocalGlasmioSymbolTypeface
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.ui.GlasmioSegmentedControl
import io.github.neoruaa.glasmio.ui.GlasmioTabBar
import io.github.neoruaa.glasmio.ui.GlasmioTabItem
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** One measured lens renderer for Fragment phone and tablet; the native drawer has no cell. */
@Composable
internal fun FragmentGlassNavigation(
    snapshot: NavigationSnapshot,
    backdrop: Backdrop,
    foreground: Color,
    accent: Color,
    blurDp: Int,
    select: (Int) -> Int?,
    onGeometry: (Boolean) -> Unit,
    onDrawn: (Long) -> Unit,
    hostContext: Context,
    onDrawer: () -> Unit = {},
    panelHeightPx: Int = 0,
) {
    if (snapshot.placement == NavigationPlacement.TOP) {
        val density = LocalDensity.current
        var measuredWidth by remember { mutableIntStateOf(0) }
        var measuredHeight by remember { mutableIntStateOf(0) }
        val tabs = remember(snapshot.tabs, foreground) { snapshot.tabs.map { tab ->
            GlassTab(tab.id, tab.label, tab.icon,
                tab.enabled, isSearch = tab.isSearch)
        } }
        val drawer = remember(foreground) { GlassSidebarIcon(foreground.toArgb()) }
        val drawn = rememberUpdatedState(onDrawn)
        LaunchedEffect(snapshot.renderable, snapshot.revision, measuredWidth, measuredHeight) {
            onGeometry(snapshot.renderable && measuredWidth > 1 && measuredHeight > 1)
        }
        if (!snapshot.renderable) return
        Box(Modifier.fillMaxSize().onGloballyPositioned { measuredWidth = it.size.width; measuredHeight = it.size.height }
            .drawWithContent { drawContent(); drawn.value(snapshot.revision) }) {
            FragmentTabletNavigation(tabs, checkNotNull(snapshot.selectedId), accent, foreground, backdrop,
                onSelect = { id -> select(id) ?: snapshot.selectedId ?: id },
                panelHeight = if (panelHeightPx > 1) with(density) { panelHeightPx.toDp() } else 56.dp,
                panelBlur = blurDp.dp,
                drawerIcon = drawer, drawerDescription = ModuleText.OPEN_SIDEBAR.text(), onDrawer = onDrawer,
                hostContext = hostContext)
        }
        return
    }
    val tabs = snapshot.tabs
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val measurer = rememberTextMeasurer()
    val labels = remember(tabs, density, measurer) {
        tabs.map { measurer.measure(it.label, TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium), maxLines = 1) }
    }
    val icons = remember(tabs) { tabs.map { it.icon?.let(::copyNavigationIcon) } }
    val scope = rememberCoroutineScope()
    val selection = rememberUpdatedState(select)
    val confirmed = rememberUpdatedState(snapshot.selectedId)
    val drawn = rememberUpdatedState(onDrawn)
    var highlightPosition by remember { mutableStateOf(Offset.Zero) }
    val highlight = remember(scope) { InteractiveHighlight(scope) { _, _ -> highlightPosition } }
    val capsule = remember { Capsule() }
    val center = remember { Animatable(0f) }
    val width = remember { Animatable(0f) }
    val press = remember { Animatable(0f) }
    var dragging by remember { mutableStateOf(false) }
    var pointerX by remember { mutableFloatStateOf(0f) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panelWidth = with(density) { maxWidth.toPx() }
        val panelHeight = with(density) { maxHeight.toPx() }
        val cells = NavigationGeometry.cells(tabs.map { it.id }, labels.map { it.size.width + with(density) { 28.dp.toPx() } },
            tabs.map { it.enabled }, panelWidth, with(density) { 48.dp.toPx() }, with(density) { 4.dp.toPx() }, rtl)
        val geometryReady = cells.isNotEmpty() && snapshot.renderable
        LaunchedEffect(geometryReady, snapshot.revision) { onGeometry(geometryReady) }
        val selectedCell = cells.firstOrNull { it.id == snapshot.selectedId }
        LaunchedEffect(selectedCell, dragging) {
            if (!dragging && selectedCell != null) {
                launch { center.animateTo(selectedCell.center, spring(0.8f, 500f)) }
                launch { width.animateTo(selectedCell.width, spring(0.8f, 500f)) }
            }
        }
        if (!geometryReady || selectedCell == null) return@BoxWithConstraints
        val material = if (foreground == Color.White) Color(0xff121212).copy(alpha = .4f)
            else Color(0xfffafafa).copy(alpha = .4f)
        Box(Modifier.fillMaxSize()
            .pointerInput(cells, snapshot.revision) {
                try {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val hit = NavigationGeometry.hit(cells, down.position.x) ?: return@awaitEachGesture
                        down.consume()
                        var active = down.id
                        val origin = down.position
                        var moved = false
                        var released = false
                        pointerX = down.position.x
                        dragging = true
                        highlightPosition = down.position
                        highlight.startPress(down.position)
                        scope.launch { press.animateTo(1f, spring(.8f, 700f)) }
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                var change = event.changes.firstOrNull { it.id == active }
                                if (change == null || !change.pressed) {
                                    val successor = event.changes.firstOrNull { it.pressed }
                                    if (successor == null) { released = change != null; break }
                                    active = successor.id
                                    change = successor
                                }
                                if (change.isConsumed) break
                                if (abs(change.position.y - origin.y) > viewConfiguration.touchSlop * 2 &&
                                    abs(change.position.y - origin.y) > abs(change.position.x - origin.x)) break
                                moved = moved || (change.position - origin).getDistance() > viewConfiguration.touchSlop
                                pointerX = change.position.x.coerceIn(cells.minOf { it.start }, cells.maxOf { it.end })
                                highlightPosition = change.position
                                val target = NavigationGeometry.nearestEnabled(cells, pointerX)
                                if (target != null) {
                                    scope.launch { center.snapTo(pointerX) }
                                    scope.launch { width.snapTo(target.width) }
                                }
                                change.consume()
                            }
                            if (released) {
                                val target = if (moved) NavigationGeometry.nearestEnabled(cells, pointerX) else hit
                                target?.let { selection.value(it.id) }
                            }
                        } finally {
                            dragging = false
                            highlight.endPress()
                            scope.launch { press.animateTo(0f, spring(.85f, 500f)) }
                            // Rejected native actions settle back to the confirmed native destination.
                            cells.firstOrNull { it.id == confirmed.value }?.let { cell ->
                                scope.launch { center.animateTo(cell.center, spring(.8f, 500f)) }
                                scope.launch { width.animateTo(cell.width, spring(.8f, 500f)) }
                            }
                        }
                    }
                } finally {
                    dragging = false
                    highlight.cancelPress()
                    scope.launch { press.snapTo(0f) }
                }
            }
            .glasmioNavigationMaterial(backdrop, capsule, material, blurDp.dp, 24.dp) { press.value }
            .clip(capsule).then(highlight.modifier))
        Box(Modifier.absoluteOffset { IntOffset((center.value - width.value / 2).roundToInt(), 4.dp.roundToPx()) }
            .layout { measurable, constraints ->
                val widthPx = width.value.roundToInt().coerceIn(1, constraints.maxWidth.coerceAtLeast(1))
                val child = measurable.measure(constraints.copy(minWidth = widthPx, maxWidth = widthPx))
                layout(child.width, child.height) { child.place(0, 0) }
            }
            .height(with(density) { (panelHeight - 8.dp.toPx()).coerceAtLeast(1f).toDp() })
            .graphicsLayer { scaleX = 1f + .08f * press.value; scaleY = 1f + .08f * press.value }
            .glasmioNavigationMaterial(backdrop, capsule, accent.copy(alpha = .14f), blurDp.dp, 12.dp))
        Canvas(Modifier.fillMaxSize().drawWithContent {
            drawContent()
            if (geometryReady) drawn.value(snapshot.revision)
        }) {
            cells.forEachIndexed { index, cell ->
                val tab = tabs[index]
                val selected = tab.id == snapshot.selectedId
                val tint = if (selected) accent else foreground
                val label = labels[index]
                val iconSize = minOf(22.dp.toPx(), panelHeight * .4f)
                icons[index]?.let { icon ->
                    val canvas = drawContext.canvas.nativeCanvas
                    val save = canvas.save()
                    try {
                        canvas.translate(cell.center - iconSize / 2, maxOf(4.dp.toPx(), (panelHeight - iconSize - label.size.height - 4.dp.toPx()) / 2))
                        icon.setTint(tint.toArgb())
                        icon.alpha = if (tab.enabled) 255 else 90
                        icon.setBounds(0, 0, iconSize.toInt(), iconSize.toInt())
                        icon.draw(canvas)
                    } finally { canvas.restoreToCount(save) }
                }
                drawText(label, color = if (tab.enabled) tint else tint.copy(alpha = .4f),
                    topLeft = Offset(cell.center - label.size.width / 2, panelHeight - label.size.height - 8.dp.toPx()))
            }
        }
        cells.forEachIndexed { index, cell ->
            val tab = tabs[index]
            Box(Modifier.absoluteOffset(x = with(density) { cell.start.toDp() })
                .width(with(density) { cell.width.toDp() }).fillMaxHeight()
                .semantics {
                    contentDescription = tab.label; selected = tab.id == snapshot.selectedId; role = Role.Tab
                    if (!tab.enabled) disabled()
                    onClick { if (tab.enabled) selection.value(tab.id); tab.enabled }
                })
        }
    }
}

/** Maps the host menu onto Glasmio's landscape tabs and keeps the host's confirmed selection. */
@Composable
internal fun FragmentTabletNavigation(
    tabs: List<GlassTab>,
    selectedId: Int,
    accent: Color,
    foreground: Color,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    panelHeight: Dp,
    panelBlur: Dp,
    drawerIcon: Drawable?,
    drawerDescription: String,
    onDrawer: (() -> Unit)?,
    hostContext: Context,
    adaptiveForeground: Boolean = false,
) {
    if (tabs.size < 2 || tabs.none { it.id == selectedId } || tabs.map { it.id }.distinct().size != tabs.size) return
    val search = tabs.last().takeIf { it.isSearch && tabs.count(GlassTab::isSearch) == 1 }
    val fitsNativeTabs = search != null && tabs.all(GlassTab::enabled) && tabs.dropLast(1).none { it.icon != null }
    val colors = remember(accent, foreground) {
        defaultGlassColors(isDark = foreground.luminance() >= .5f, accent = accent).copy(content = foreground)
    }
    val appearance = LocalGlassAppearance.current.copy(adaptiveColorScheme = adaptiveForeground)

    CompositionLocalProvider(LocalGlassColors provides colors, LocalGlassAppearance provides appearance) {
        val material = rememberGlassMaterialContext()
        ProvideGlassMaterialContext(material) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                if (constraints.maxWidth <= 1 || constraints.maxHeight <= 1) return@BoxWithConstraints
                val sampling = material.luminanceState?.let { Modifier.sampleBackdropLuminance(backdrop, it) } ?: Modifier
                if (search != null && fitsNativeTabs) {
                    val items = remember(tabs) {
                        tabs.dropLast(1).map { GlasmioTabItem(it.id, it.title, SfSymbol.MusicNote) }
                    }
                    val configuration = LocalConfiguration.current
                    val searchVector = remember(hostContext, configuration) { tabletSearchVector(hostContext) }
                    val fallbackIcons = LocalGlasmioIconResolver.current
                    val icons = remember(searchVector, fallbackIcons) {
                        GlasmioIconResolver { name ->
                            when (name) {
                                "sidebar.left" -> GlassSidebarIcon.tabBarVector
                                SfSymbol.Search.systemName -> searchVector
                                else -> null
                            } ?: fallbackIcons.resolve(name)
                        }
                    }
                    var rejectedSelection by remember(tabs) { mutableIntStateOf(0) }
                    val select: (Int) -> Unit = { id ->
                        if (onSelect(id) != id) rejectedSelection++
                    }
                    CompositionLocalProvider(
                        LocalGlasmioIconResolver provides icons,
                        LocalGlasmioSymbolTypeface provides null,
                    ) {
                        key(tabs.map(GlassTab::id), rejectedSelection) {
                            GlasmioTabBar(
                                items = items,
                                selectedKey = selectedId,
                                onSelected = select,
                                onSearchClick = { select(search.id) },
                                searchKey = search.id,
                                searchLabel = search.title,
                                onSidebarToggle = onDrawer,
                                sidebarToggleLabel = drawerDescription,
                                backdrop = backdrop,
                                modifier = Modifier.widthIn(max = maxWidth).then(sampling),
                            )
                        }
                    }
                } else {
                    TabletNavigationFallback(tabs, selectedId, backdrop, onSelect,
                        maxWidth, minOf(maxHeight, panelHeight * GlassPolicy.TABLET_NAV_HEIGHT_FRACTION),
                        panelBlur, drawerIcon, drawerDescription, onDrawer, sampling)
                }
            }
        }
    }
}

private fun tabletSearchVector(context: Context): ImageVector? = runCatching {
    val resources = context.resources
    val id = resources.getIdentifier("ic_uitabbar_search", "drawable", context.packageName)
    if (id == 0) return@runCatching null
    val vector = ImageVector.vectorResource(context.theme, resources, id)
    // The host's magnifier is one flat path padded for the 56 dp tab glyph slot. Fill
    // Glasmio's 17 dp icon slot with its visible ink while leaving the action cell intact.
    val path = vector.root.singleOrNull() as? VectorPath ?: return@runCatching vector
    val ink = PathParser().addPathNodes(path.pathData).toPath().getBounds()
    val viewport = maxOf(ink.width, ink.height)
    if (viewport <= 0f || !viewport.isFinite()) return@runCatching vector
    ImageVector.Builder(vector.name, 17.dp, 17.dp, viewport, viewport)
        .addGroup(translationX = viewport / 2f - ink.center.x, translationY = viewport / 2f - ink.center.y)
        .addPath(path.pathData, pathFillType = path.pathFillType, fill = SolidColor(Color.Black))
        .build()
}.onFailure { Log.w("AMPP-Glass", "Unable to load the tablet search glyph", it) }.getOrNull()

/** Glasmio's custom-content control supports host menus without its standard trailing Search. */
@Composable
private fun TabletNavigationFallback(
    tabs: List<GlassTab>,
    selectedId: Int,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    availableWidth: Dp,
    height: Dp,
    panelBlur: Dp,
    drawerIcon: Drawable?,
    drawerDescription: String,
    onDrawer: (() -> Unit)?,
    sampling: Modifier,
) {
    if (height <= 4.dp) return
    val density = LocalDensity.current
    val typography = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val drawerWidth = if (onDrawer == null) 0.dp else height - 4.dp
    val width = remember(tabs, measurer, density, typography, drawerWidth, availableWidth) {
        with(density) {
            minOf(availableWidth, huggedCapsuleWidth(
                contentWidths = tabs.map { tab ->
                    if (tab.icon != null) 24.dp.toPx() else measurer.measure(tab.title, typography, maxLines = 1).size.width.toFloat()
                },
                iconOnly = tabs.map { it.icon != null },
                textPadding = GlassPolicy.TABLET_TAB_PADDING_DP.dp.toPx(),
                iconPadding = GlassPolicy.TABLET_ICON_TAB_PADDING_DP.dp.toPx(),
                leadingWidth = drawerWidth.toPx(),
                inset = GlassPolicy.TAB_ROW_INSET_DP.dp.toPx(),
            ).toDp())
        }
    }
    val items = remember(tabs) { tabs.map { it.id to it.title } }
    val tabsById = remember(tabs) { tabs.associateBy(GlassTab::id) }
    GlassSurface(
        modifier = Modifier.width(width).height(height).then(sampling),
        backdrop = backdrop,
        shape = Capsule(),
        style = GlassSurfaceStyle.Navigation,
        frostRadius = panelBlur.takeUnless { it == GlassPolicy.PANEL_BLUR_DP.dp },
    ) {
        val colors = LocalGlassColors.current
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (onDrawer != null) {
                Box(
                    Modifier.width(drawerWidth).fillMaxHeight()
                        .semantics { contentDescription = drawerDescription }
                        .clickable(role = Role.Button, onClick = onDrawer),
                    contentAlignment = Alignment.Center,
                ) { TabletNavigationIcon(drawerIcon, colors.content) }
            }
            if (tabs.all(GlassTab::enabled)) {
                GlasmioSegmentedControl(
                    items = items,
                    selected = selectedId,
                    onSelected = { onSelect(it) },
                    modifier = Modifier.weight(1f),
                    backdrop = backdrop,
                    height = height,
                    deferSelection = true,
                ) { id, selected ->
                    TabletNavigationCell(tabsById.getValue(id), typography,
                        color = if (selected) colors.accent else colors.content)
                }
            } else {
                // The library's segmented control enables/disables the entire track, so keep
                // the native semantics on individual destinations when their availability differs.
                Row(Modifier.weight(1f).fillMaxHeight().selectableGroup()) {
                    tabs.forEach { tab ->
                        val selected = tab.id == selectedId
                        val color = if (selected) colors.accent else colors.content
                        Box(
                            Modifier.weight(1f).fillMaxHeight().clip(Capsule())
                                .semantics { contentDescription = tab.title }
                                .selectable(selected, enabled = tab.enabled, role = Role.Tab,
                                    onClick = { onSelect(tab.id) }),
                            contentAlignment = Alignment.Center,
                        ) { TabletNavigationCell(tab, typography, color.copy(alpha = if (tab.enabled) 1f else .4f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabletNavigationCell(tab: GlassTab, typography: TextStyle, color: Color) {
    if (tab.icon != null) TabletNavigationIcon(tab.icon, color)
    else BasicText(tab.title, style = typography.copy(color = color), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TabletNavigationIcon(source: Drawable?, tint: Color) {
    val icon = if (source is GlassSidebarIcon) {
        remember(tint) { GlassSidebarIcon(tint.toArgb()) }
    } else {
        remember(source) { source?.let(::copyNavigationIcon) }
    } ?: return
    Canvas(Modifier.size(24.dp)) {
        icon.setTint(tint.toArgb())
        icon.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
        icon.draw(drawContext.canvas.nativeCanvas)
    }
}

/** Copy once per menu revision; never tint or resize the host-owned drawable during animation. */
private fun copyNavigationIcon(original: Drawable): Drawable {
    original.constantState?.newDrawable()?.mutate()?.let { return it }
    val bitmap = android.graphics.Bitmap.createBitmap(original.intrinsicWidth.coerceAtLeast(1),
        original.intrinsicHeight.coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
    val bounds = android.graphics.Rect(original.bounds)
    try {
        original.setBounds(0, 0, bitmap.width, bitmap.height)
        original.draw(android.graphics.Canvas(bitmap))
    } finally { original.bounds = bounds }
    @Suppress("DEPRECATION")
    return android.graphics.drawable.BitmapDrawable(bitmap)
}
