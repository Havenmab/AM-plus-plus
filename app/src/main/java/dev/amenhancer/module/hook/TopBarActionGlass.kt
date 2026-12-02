package dev.amenhancer.module.hook

import android.graphics.Typeface
import android.os.Build
import android.util.Log
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.glass.ViewBackdrop
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.LocalGlasmioDisplayCutoutFixEnabled
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.GlassSurfaceStyle
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.GlasmioToolbarActionGroup
import io.github.neoruaa.glasmio.glass.GlasmioToolbarActionStyle
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioMenu
import io.github.neoruaa.glasmio.ui.GlasmioMenuItem

private val ToolbarAccent = Color(0xFFFF2D55)

@Composable
internal fun TopBarActionCluster(
    actions: List<TopBarAction>,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 44.dp,
    accent: Color = ToolbarAccent,
    foreground: Color? = null,
    adaptiveForeground: Boolean = false,
    symbolTypeface: Typeface? = null,
    onSlotPositioned: ((TopBarAction, Rect) -> Unit)? = null,
    onAction: (TopBarAction) -> Unit = { it.onClick() },
) {
    if (actions.isEmpty()) return
    TopBarGlassTheme(backdrop, accent, foreground, adaptiveForeground, symbolTypeface) {
        Box(modifier, contentAlignment = Alignment.Center) {
            GlasmioToolbarActionGroup(style = GlasmioToolbarActionStyle.Merged) {
                for (action in actions) key(action.anchor) {
                    GlasmioIconButton(
                        onClick = { onAction(action) },
                        modifier = if (onSlotPositioned == null) Modifier
                            else Modifier.onGloballyPositioned { onSlotPositioned(action, it.boundsInRoot()) },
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
            }
        }
    }
}

internal class TopBarMenuPresenter {
    internal class Request(val anchor: View, val bounds: Rect, val menu: TopBarMenu) {
        var expanded by mutableStateOf(true)
        private var selecting = false
        private var dismissed = false

        fun select(item: TopBarMenuItem, close: () -> Unit) {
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

    fun show(anchor: View, menu: TopBarMenu, slot: Rect? = null): Boolean {
        val view = host ?: return false
        if (!view.isAttachedToWindow || !anchor.isShown || anchor.windowToken != view.windowToken ||
            anchor.width == 0 || anchor.height == 0 || menu.items.isEmpty()) return false

        val position = IntArray(2)
        val bounds = if (slot != null && !slot.isEmpty) {
            view.getLocationInWindow(position)
            slot.translate(Offset(position[0].toFloat(), position[1].toFloat()))
        } else {
            anchor.getLocationInWindow(position)
            val left = position[0].toFloat()
            val top = position[1].toFloat()
            Rect(left, top, left + anchor.width, top + anchor.height)
        }
        val previous = request
        request = Request(anchor, bounds, menu)
        previous?.release()
        return true
    }

    fun dismiss() {
        val current = request
        request = null
        current?.release()
    }

    fun dismiss(request: Request) {
        if (this.request === request) dismiss() else request.release()
    }
}

/** Mounted once in an attached glass island so the popup belongs to the host window. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun TopBarActionMenus(
    presenter: TopBarMenuPresenter,
    backdrop: Backdrop,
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
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) { presenter.dismiss(request) }
            }
            request.anchor.addOnAttachStateChangeListener(listener)
            if (!request.anchor.isAttachedToWindow) presenter.dismiss(request)
            onDispose { request.anchor.removeOnAttachStateChangeListener(listener) }
        }
        val popupBackdrop = remember(backdrop) { (backdrop as? ViewBackdrop)?.forPopup() ?: backdrop }
        TopBarGlassTheme(popupBackdrop, accent, foreground, false, symbolTypeface) {
            val title = request.menu.title?.toString()?.takeIf(String::isNotBlank)
            val items = request.menu.items
            GlasmioMenu(
                expanded = request.expanded,
                onExpandedChange = { request.expanded = it },
                itemCount = items.size + if (title == null) 0 else 1,
                backdrop = popupBackdrop,
                keepAnchorVisible = true,
                externalAnchorBounds = request.bounds,
                forceBelowAnchor = true,
                exportChildBackdrop = false,
                anchor = {},
                morphFromAnchor = false,
                anchorEnabled = false,
                onClosed = { presenter.dismiss(request) },
            ) { childBackdrop, close ->
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (title != null) {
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
                    for (item in items) {
                        val icon = item.icon?.systemName
                        GlasmioMenuItem(
                            title = item.label.toString(),
                            onClick = { request.select(item, close) },
                            modifier = if (item.selected) Modifier.semantics { selected = true } else Modifier,
                            systemName = if (item.selected) "checkmark" else icon,
                            iconTint = accent.takeIf { item.selected },
                            backdrop = childBackdrop,
                            enabled = item.enabled,
                            trailing = if (item.selected && icon != null && icon != "checkmark") {
                                { SfIcon(systemName = icon, contentDescription = null, size = 20.dp) }
                            } else null,
                        )
                    }
                }
            }
        }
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
