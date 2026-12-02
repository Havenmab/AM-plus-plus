package dev.amenhancer.module.hook

import android.graphics.Typeface
import android.os.Build
import android.util.Log
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.glass.ViewBackdrop
import dev.amenhancer.module.R
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.LocalGlasmioDisplayCutoutFixEnabled
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.GlassSurfaceStyle
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.GlasmioMenuAnchorState
import io.github.neoruaa.glasmio.glass.glasmioMenuAnchor
import io.github.neoruaa.glasmio.glass.rememberGlasmioMenuAnchorState
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenu
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenuItem
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioMenu
import io.github.neoruaa.glasmio.ui.GlasmioMenuItem
import java.util.IdentityHashMap

private val ToolbarAccent = Color(0xFFFF2D55)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun TopBarActionCluster(
    actions: List<TopBarAction>,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    menu: TopBarMenuPresenter,
    menuBackdrop: ViewBackdrop,
    buttonSize: Dp = 44.dp,
    accent: Color = ToolbarAccent,
    foreground: Color? = null,
    adaptiveForeground: Boolean = false,
    symbolTypeface: Typeface? = null,
    alignEnd: Boolean = false,
    onEmpty: () -> Unit = {},
    onAction: (TopBarAction) -> Unit = { it.onClick() },
) {
    TopBarGlassTheme(backdrop, accent, foreground, adaptiveForeground, symbolTypeface) {
        Box(modifier.fillMaxSize()) {
            TopBarActionLayout(actions, buttonSize, alignEnd, onEmpty) { action ->
                GlasmioIconButton(
                    onClick = { onAction(action) },
                    modifier = TopBarMenuAnchor(action, menu, onAction),
                    style = GlassSurfaceStyle.Navigation,
                    size = buttonSize,
                    enabled = action.enabled,
                ) {
                    SfIcon(
                        systemName = action.icon.systemName,
                        contentDescription = action.label?.toString(),
                        mirrored = action.icon == TopBarActionIcon.Back,
                        size = minOf(buttonSize * .5f, 22.dp),
                    )
                }
            }
            TopBarActionMenus(menu, menuBackdrop, accent, foreground, symbolTypeface)
        }
    }
}

@Composable
private fun TopBarMenuAnchor(
    action: TopBarAction,
    menu: TopBarMenuPresenter,
    onAction: (TopBarAction) -> Unit,
): Modifier {
    if (!action.enabled) return Modifier
    when (action.icon) {
        TopBarActionIcon.Filter, TopBarActionIcon.Sort,
        TopBarActionIcon.Share, TopBarActionIcon.More -> Unit
        else -> return Modifier
    }
    val source = rememberGlasmioMenuAnchorState()
    DisposableEffect(menu, action.anchor, source) {
        menu.bind(action.anchor, source)
        onDispose { menu.unbind(action.anchor, source) }
    }
    return Modifier.glasmioMenuAnchor(source, onOpenMenu = { onAction(action) })
}

internal class TopBarMenuPresenter {
    internal class Request(val source: GlasmioMenuAnchorState, val menu: TopBarMenu) {
        var expanded by mutableStateOf(true)
        private var selecting = false
        private var dismissed = false

        fun select(item: TopBarMenuItem, close: () -> Unit = {}) {
            if (!expanded || dismissed) return
            selecting = true
            try {
                close()
                runCatching(item.onClick).onFailure { reportFailure("select", it) }
            } finally {
                selecting = false
                release()
            }
        }

        fun release() {
            if (selecting || dismissed) return
            dismissed = true
            runCatching(menu.onDismiss).onFailure { reportFailure("dismiss", it) }
        }

        private fun reportFailure(action: String, error: Throwable) {
            Log.w("AMPP-TopBarGlass", "Could not $action toolbar menu", error)
            ModernXposedRuntime.log("Glasmio toolbar menu could not $action", error)
        }
    }

    private val sources = IdentityHashMap<View, GlasmioMenuAnchorState>()
    private var host: View? = null
    var request by mutableStateOf<Request?>(null)
        private set

    fun attach(view: View) { host = view }

    fun detach(view: View) {
        if (host === view) {
            host = null
            dismiss()
        }
    }

    fun bind(anchor: View, source: GlasmioMenuAnchorState) {
        sources[anchor] = source
    }

    fun unbind(anchor: View, source: GlasmioMenuAnchorState) {
        if (sources[anchor] !== source) return
        sources.remove(anchor)
        if (request?.source === source) dismiss()
    }

    fun show(anchor: View, menu: TopBarMenu): Boolean {
        val view = host ?: return false
        val source = sources[anchor] ?: return false
        if (!view.isAttachedToWindow || !anchor.isShown || anchor.windowToken != view.windowToken ||
            source.bounds?.isEmpty != false || menu.items.isEmpty()) return false

        val previous = request
        request = Request(source, menu)
        previous?.source?.release()
        previous?.release()
        return true
    }

    fun dismiss() {
        val current = request
        request = null
        current?.source?.release()
        current?.release()
    }

    fun dismissUnless(owns: (View) -> Boolean) {
        val current = request ?: return
        if (!owns(current.menu.anchor)) dismiss()
    }

    fun dismiss(request: Request) {
        if (this.request === request) dismiss() else request.release()
    }
}

/** Mounted once in an attached glass island so the popup belongs to the host window. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun TopBarActionMenus(
    presenter: TopBarMenuPresenter,
    backdrop: ViewBackdrop,
    accent: Color = ToolbarAccent,
    foreground: Color? = null,
    symbolTypeface: Typeface? = null,
) {
    val view = LocalView.current
    DisposableEffect(presenter, view) {
        presenter.attach(view)
        onDispose { presenter.detach(view) }
    }
    val request = presenter.request ?: return
    key(request) {
        DisposableEffect(request) {
            val anchor = request.menu.anchor
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) { presenter.dismiss(request) }
            }
            anchor.addOnAttachStateChangeListener(listener)
            if (!anchor.isAttachedToWindow) presenter.dismiss(request)
            onDispose { anchor.removeOnAttachStateChangeListener(listener) }
        }
        val popupBackdrop = remember(backdrop) { backdrop.forPopup() }
        TopBarGlassTheme(popupBackdrop, accent, foreground, false, symbolTypeface) {
            val title = request.menu.title?.toString()?.takeIf(String::isNotBlank)
            val items = request.menu.items
            if (items.any { it.children.isNotEmpty() }) {
                val rows = remember(request, accent) { items.map { it.cascadingItem(request, accent) } }
                GlasmioCascadingMenu(
                    anchorBounds = request.source.bounds,
                    items = rows,
                    title = title ?: stringResource(R.string.top_bar_menu),
                    expandedDescription = stringResource(R.string.top_bar_menu_expanded),
                    collapsedDescription = stringResource(R.string.top_bar_menu_collapsed),
                    // Glasmio invokes the selected row immediately after onDismiss at the end of collapse.
                    onDismiss = { view.post { presenter.dismiss(request) } },
                    backdrop = popupBackdrop,
                    menuAnchorState = request.source,
                    useAccentIcons = false,
                    headerContentHeight = if (title == null) 0.dp else 44.dp,
                    headerContent = if (title == null) null else { _ -> TopBarMenuTitle(title) },
                )
            } else {
                GlasmioMenu(
                    expanded = request.expanded,
                    onExpandedChange = { request.expanded = it },
                    itemCount = items.size + if (title == null) 0 else 1,
                    backdrop = popupBackdrop,
                    menuAnchorState = request.source,
                    externalAnchorBounds = request.source.bounds,
                    exportChildBackdrop = false,
                    anchor = {},
                    anchorEnabled = false,
                    onClosed = { presenter.dismiss(request) },
                ) { childBackdrop, close ->
                    val scroll = rememberScrollState()
                    Column(Modifier.fillMaxWidth().verticalScroll(scroll, enabled = scroll.maxValue > 0)) {
                        if (title != null) TopBarMenuTitle(title)
                        for (item in items) {
                            val icon = item.icon?.systemName
                            GlasmioMenuItem(
                                title = item.label.toString(),
                                onClick = { request.select(item, close) },
                                modifier = if (item.selected) Modifier.semantics { selected = true } else Modifier,
                                systemName = icon ?: "checkmark".takeIf { item.selected },
                                iconTint = accent.takeIf { item.selected && icon == null },
                                backdrop = childBackdrop,
                                enabled = item.enabled,
                                trailing = if (item.selected && icon != null) {
                                    { SfIcon("checkmark", contentDescription = null, size = 16.dp, tint = accent) }
                                } else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun TopBarMenuItem.cascadingItem(request: TopBarMenuPresenter.Request, accent: Color): GlasmioCascadingMenuItem =
    GlasmioCascadingMenuItem(
        title = label.toString(),
        systemName = icon?.systemName,
        icon = if (selected) {
            {
                val name = icon?.systemName
                if (name == null) {
                    SfIcon("checkmark", contentDescription = null, size = 20.dp, tint = accent)
                } else {
                    Box(Modifier.size(20.dp)) {
                        SfIcon(name, contentDescription = null, size = 17.dp, modifier = Modifier.align(Alignment.TopStart))
                        SfIcon(
                            "checkmark", contentDescription = null, size = 9.dp, tint = accent,
                            modifier = Modifier.align(Alignment.BottomEnd),
                        )
                    }
                }
            }
        } else null,
        children = children.map { it.cascadingItem(request, accent) },
        enabled = enabled,
        onClick = { request.select(this) },
    )

@Composable
private fun TopBarMenuTitle(title: String) {
    Box(
        Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            title, color = LocalGlassColors.current.secondaryContent,
            fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TopBarGlassTheme(
    backdrop: Backdrop,
    accent: Color,
    foreground: Color?,
    adaptiveForeground: Boolean,
    symbolTypeface: Typeface?,
    content: @Composable () -> Unit,
) {
    val dark = foreground?.let { it.luminance() >= .5f } ?: isSystemInDarkTheme()
    val colors = remember(dark, accent, foreground) {
        val defaults = defaultGlassColors(dark, accent)
        if (foreground == null) defaults else defaults.copy(content = foreground)
    }
    val appearance = remember(adaptiveForeground) { GlassAppearance(adaptiveColorScheme = adaptiveForeground) }
    CompositionLocalProvider(LocalGlasmioDisplayCutoutFixEnabled provides false) {
        GlasmioTheme(isDark = dark, colors = colors, appearance = appearance) {
            GlasmioBackdropProvider(backdrop) {
                GlasmioIconProvider(
                    resolver = TopBarSymbols,
                    symbolTypeface = symbolTypeface,
                    defaultTint = { LocalGlassColors.current.content },
                    content = content,
                )
            }
        }
    }
}
