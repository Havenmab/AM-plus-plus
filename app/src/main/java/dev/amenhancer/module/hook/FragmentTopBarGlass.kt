package dev.amenhancer.module.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.ViewBackdrop
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/** The page and its Compose chrome sample the same native content as navigation and the mini player. */
@RequiresApi(33)
internal class FragmentTopBarGlass(
    private val root: ViewGroup,
    private val context: Context,
    private val backdrop: ViewBackdrop,
) : TopBarActionPresenter, ViewTreeObserver.OnPreDrawListener, AutoCloseable {
    private var host: HostSubscription? = null
    private var overlay: FrameLayout? = null
    private var leading: Cluster? = null
    private var trailing: Cluster? = null
    private var tree: ViewTreeObserver? = null
    private var configuration by mutableStateOf(Configuration(root.resources.configuration))
    private var accent by mutableStateOf(Color(0xfffa233b))
    private var adaptiveForeground by mutableStateOf(false)
    private var foreground = true
    private var pageVisible = true
    private var pendingActions = emptyList<TopBarAction>()
    private var closed = false
    private var failurePending = false
    private val position = IntArray(2)
    private val origin = IntArray(2)
    private val visible = Rect()

    val needsBackdrop: Boolean
        get() = foreground && pageVisible && !closed && (leading != null || trailing != null)

    private val applyActions = Runnable {
        if (!closed && !failurePending) safely {
            val rtl = root.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val (start, end) = pendingActions.sortedBy {
                it.anchor.getLocationInWindow(position)
                if (rtl) -position[0] else position[0]
            }.partition { it.icon == TopBarActionIcon.Back || it.icon == TopBarActionIcon.Sidebar }
            leading = replace(leading, start)
            trailing = replace(trailing, end)
            if (leading == null && trailing == null) removeOverlay()
            root.invalidate()
        }
    }

    fun updateEnvironment(pageVisible: Boolean, accent: Int, adaptiveForeground: Boolean) {
        safely {
            if (this.pageVisible != pageVisible) {
                this.pageVisible = pageVisible
                if (!pageVisible) suspendClusters()
                root.invalidate()
            }
            this.accent = Color(accent)
            this.adaptiveForeground = adaptiveForeground
        }
    }

    fun foreground(active: Boolean) {
        if (closed || foreground == active) return
        safely {
            foreground = active
            leading?.glass?.foreground(active)
            trailing?.glass?.foreground(active)
            if (!active) suspendClusters()
            root.invalidate()
        }
    }

    override fun updateActions(actions: List<TopBarAction>) {
        if (closed || failurePending) return
        pendingActions = actions
        root.removeCallbacks(applyActions)
        root.post(applyActions)
    }

    override fun showMenu(menu: TopBarMenu): Boolean {
        if (!needsBackdrop || !backdrop.ready || failurePending) return false
        return runCatching {
            val cluster = when {
                leading?.owns(menu.anchor) == true -> leading
                trailing?.owns(menu.anchor) == true -> trailing
                else -> null
            }
            cluster?.showMenu(menu) == true
        }.getOrElse { fail(it); false }
    }

    override fun onPreDraw(): Boolean {
        if (!needsBackdrop || failurePending) return true
        safely {
            val updated = root.resources.configuration
            if (configuration != updated) configuration = Configuration(updated)
            val parent = overlay ?: return@safely
            parent.getLocationInWindow(origin)
            leading?.position()
            trailing?.position()
        }
        return true
    }

    private fun replace(previous: Cluster?, actions: List<TopBarAction>): Cluster? {
        if (actions.isEmpty()) {
            previous?.close()
            return null
        }
        if (previous != null && previous.matches(actions)) {
            previous.update(actions)
            return previous
        }
        previous?.close()
        val parent = overlay ?: object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    leading?.hit(event.x, event.y) != true && trailing?.hit(event.x, event.y) != true
                ) return false
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            clipChildren = false
            clipToPadding = false
            // Child translations are physical window coordinates. Compose still uses the host direction.
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            root.addView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            this@FragmentTopBarGlass.overlay = this
            tree = root.viewTreeObserver.also { it.addOnPreDrawListener(this@FragmentTopBarGlass) }
        }
        return Cluster(actions, parent)
    }

    private inner class Cluster(initial: List<TopBarAction>, private val parent: FrameLayout) : AutoCloseable {
        private var actions by mutableStateOf(initial)
        private val menu = TopBarMenuPresenter()
        private val slots = IdentityHashMap<View, ComposeRect>()
        private val bounds = Rect()
        private var sizeDp by mutableStateOf(44.dp)
        private var drawn = false
        private var replacing = false
        val glass = GlassHostView(context, bleedDp = 32, traceName = "AM++/topBar", retainTouchStream = true).apply {
            contentAlpha = .001f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            content {
                val owner = LocalView.current
                val liveBackdrop = remember(owner) { backdrop.forSlidingSurface(owner) { false } }
                CompositionLocalProvider(
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(configuration.densityDpi / 160f, configuration.fontScale),
                    LocalLayoutDirection provides if (configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                        LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    TopBarActionCluster(actions, liveBackdrop, Modifier.drawWithContent {
                        drawContent()
                        if (!drawn && size.width > 1 && size.height > 1 && backdrop.ready) {
                            drawn = true
                            root.postInvalidateOnAnimation()
                        }
                    }, buttonSize = sizeDp, accent = accent, adaptiveForeground = adaptiveForeground,
                        onSlotPositioned = { action, bounds -> slots[action.anchor] = bounds },
                        onAction = { action -> if (replacing) safely(action.onClick) },
                    )
                    TopBarActionMenus(menu, backdrop, accent)
                }
            }
            this@Cluster.parent.addView(this, FrameLayout.LayoutParams(1, 1))
            foreground(this@FragmentTopBarGlass.foreground)
        }

        fun matches(next: List<TopBarAction>): Boolean = actions.size == next.size && actions.indices.all {
            actions[it].anchor === next[it].anchor && actions[it].icon == next[it].icon
        }

        fun update(next: List<TopBarAction>) {
            if (actions == next) return
            if (replacing) {
                actions.indices.forEach { i ->
                    if (actions[i].setReplaced !== next[i].setReplaced) {
                        actions[i].setReplaced(false)
                        next[i].setReplaced(true)
                    }
                }
            }
            actions = next
        }

        fun owns(anchor: View): Boolean = replacing && actions.any { it.anchor === anchor }

        fun showMenu(model: TopBarMenu): Boolean = menu.show(model.anchor, model, slot = slots[model.anchor])

        fun hit(x: Float, y: Float): Boolean =
            replacing && !failurePending && x >= glass.translationX && x < glass.translationX + glass.width &&
                y >= glass.translationY && y < glass.translationY + glass.height

        fun position() {
            bounds.setEmpty()
            for (action in actions) {
                val view = action.anchor
                if (!view.isAttachedToWindow || !view.isShown || view.width == 0 || view.height == 0 ||
                    !view.getGlobalVisibleRect(visible)
                ) {
                    reveal(false)
                    return
                }
                view.getLocationInWindow(position)
                bounds.union(position[0] - origin[0], position[1] - origin[1],
                    position[0] - origin[0] + view.width, position[1] - origin[1] + view.height)
            }
            val density = root.resources.displayMetrics.density
            val gap = (8 * density).roundToInt()
            val button = minOf((44 * density).roundToInt(), bounds.height(),
                (bounds.width() - gap * (actions.size - 1)) / actions.size)
            if (button < (30 * density).roundToInt()) {
                reveal(false)
                return
            }
            val width = button * actions.size + gap * (actions.size - 1)
            val x = bounds.centerX() - width / 2
            val y = bounds.centerY() - button / 2
            if (x < 0 || y < 0 || x + width > parent.width || y + button > parent.height) {
                reveal(false)
                return
            }
            sizeDp = (button / density).dp
            val params = glass.layoutParams as FrameLayout.LayoutParams
            val moved = glass.translationX != x.toFloat() || glass.translationY != y.toFloat()
            if (moved) {
                glass.translationX = x.toFloat()
                glass.translationY = y.toFloat()
            }
            val needsLayout = params.width != width || params.height != button
            if (needsLayout) {
                params.width = width
                params.height = button
                glass.layoutParams = params
                drawn = false
            }
            if (moved && drawn) backdrop.invalidateConsumers()
            reveal(drawn && backdrop.ready && glass.width == width && glass.height == button)
        }

        fun reveal(ready: Boolean) {
            if (replacing == ready) return
            replacing = ready
            if (!ready) menu.dismiss()
            glass.contentAlpha = if (ready) 1f else .001f
            glass.importantForAccessibility = if (ready) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            actions.forEach { it.setReplaced(ready) }
        }

        override fun close() {
            reveal(false)
            parent.removeView(glass)
        }
    }

    private fun suspendClusters() {
        leading?.reveal(false)
        trailing?.reveal(false)
    }

    private fun removeOverlay() {
        tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        tree = null
        overlay?.let(root::removeView)
        overlay = null
    }

    private inline fun safely(block: () -> Unit) {
        if (closed || failurePending) return
        runCatching(block).onFailure(::fail)
    }

    private fun fail(error: Throwable) {
        if (closed || failurePending) return
        failurePending = true
        report("Restoring Apple Music toolbar", error)
        root.post { close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        root.removeCallbacks(applyActions)
        runCatching { host?.close() }.onFailure { report("Releasing toolbar observers", it) }
        host = null
        runCatching { leading?.close() }.onFailure { report("Releasing leading toolbar buttons", it) }
        leading = null
        runCatching { trailing?.close() }.onFailure { report("Releasing trailing toolbar buttons", it) }
        trailing = null
        removeOverlay()
    }

    companion object {
        fun attach(root: ViewGroup, backdrop: ViewBackdrop, moduleContext: () -> Context): FragmentTopBarGlass? {
            val build = targetBuild(root.context)
            if (!AppleMusicTopBarFactory.supports(build)) return null
            return runCatching {
                val presenter = FragmentTopBarGlass(root, moduleContext(), backdrop)
                val subscription = AppleMusicTopBarFactory.install(root, build, presenter)
                if (subscription == null) {
                    presenter.close()
                    null
                } else {
                    presenter.host = subscription
                    presenter
                }
            }.getOrElse {
                report("Keeping Apple Music toolbar", it)
                null
            }
        }

        private fun report(message: String, error: Throwable) {
            Log.w("AMPP-TopBarGlass", message, error)
            ModernXposedRuntime.log(message, error)
        }
    }
}
