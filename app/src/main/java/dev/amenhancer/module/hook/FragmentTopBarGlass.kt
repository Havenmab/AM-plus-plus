package dev.amenhancer.module.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.ViewBackdrop
import kotlin.math.roundToInt

/** The page and its Compose chrome sample the same native content as navigation and the mini player. */
@RequiresApi(33)
internal class FragmentTopBarGlass(
    private val root: ViewGroup,
    private val context: Context,
    private val backdrop: ViewBackdrop,
    private val onMenuOpened: () -> Unit,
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
    private var retainedBack: TopBarAction? = null
    private var closed = false
    private var failurePending = false
    private val position = IntArray(2)
    private val touchOrigin = IntArray(2)
    private val origin = IntArray(2)
    private val windowOrigin = IntArray(2)
    private val visible = Rect()
    private val marginResource = root.resources.getIdentifier("endMargin", "dimen", root.context.packageName)
    private var leftEdge = 0
    private var rightEdge = 0
    private var topInset = 0

    val needsBackdrop: Boolean
        get() = foreground && pageVisible && !closed && (leading != null || trailing != null)

    val menuOpen: Boolean get() = leading?.menuOpen == true || trailing?.menuOpen == true

    fun containsTouchOrigin(event: MotionEvent): Boolean {
        val parent = overlay ?: return false
        parent.getLocationOnScreen(touchOrigin)
        val x = event.rawX - touchOrigin[0]
        val y = event.rawY - touchOrigin[1]
        return leading?.hit(x, y) == true || trailing?.hit(x, y) == true
    }

    private val releaseBack = Runnable {
        retainedBack = null
        applyPendingActions()
    }
    private val applyActions = Runnable(::applyPendingActions)

    private fun applyPendingActions() {
        if (!closed && !failurePending) safely {
            val rtl = root.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val ordered = pendingActions.sortedBy {
                it.anchor.getLocationInWindow(position)
                if (rtl) -position[0] else position[0]
            }
            val (start, end) = ordered.partition { it.icon == TopBarActionIcon.Back || it.icon == TopBarActionIcon.Sidebar }
            val back = start.firstOrNull { it.icon == TopBarActionIcon.Back }
            if (back != null) {
                root.removeCallbacks(releaseBack)
                retainedBack = back
            } else if (retainedBack?.enabled == true) {
                // The destination may compose its controls after its fragment first lays out.
                retainedBack = retainedBack?.copy(enabled = false)
                root.postDelayed(releaseBack, BACK_HANDOFF_MS)
            }
            val handoff = retainedBack?.takeIf { back == null && start.isEmpty() }
            leading = updateCluster(leading, if (handoff == null) start else listOf(handoff), alignEnd = false)
            trailing = updateCluster(trailing, end, alignEnd = true)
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
            (cluster?.showMenu(menu) == true).also { if (it) onMenuOpened() }
        }.getOrElse { fail(it); false }
    }

    override fun onPreDraw(): Boolean {
        if (!needsBackdrop || failurePending) return true
        safely {
            val updated = root.resources.configuration
            if (configuration != updated) configuration = Configuration(updated)
            val parent = overlay ?: return@safely
            parent.getLocationInWindow(origin)
            val window = root.rootView
            window.getLocationInWindow(windowOrigin)
            val insets = root.rootWindowInsets?.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val margin = if (marginResource != 0) root.resources.getDimensionPixelSize(marginResource)
                else (16 * root.resources.displayMetrics.density).roundToInt()
            leftEdge = maxOf(0, windowOrigin[0] + (insets?.left ?: 0) - origin[0]) + margin
            rightEdge = minOf(parent.width, windowOrigin[0] + window.width - (insets?.right ?: 0) - origin[0]) - margin
            topInset = (insets?.top ?: 0) + windowOrigin[1] - origin[1]
            leading?.position()
            trailing?.position()
        }
        return true
    }

    private fun updateCluster(previous: Cluster?, actions: List<TopBarAction>, alignEnd: Boolean): Cluster? {
        if (previous != null) {
            previous.update(actions)
            return previous
        }
        if (actions.isEmpty()) return null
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
        return Cluster(actions, parent, alignEnd)
    }

    private fun releaseEmptyCluster(cluster: Cluster) {
        root.post {
            safely {
                if (cluster.hasActions) return@safely
                if (leading === cluster) leading = null
                else if (trailing === cluster) trailing = null
                else return@safely
                cluster.close()
                if (leading == null && trailing == null) removeOverlay()
                root.invalidate()
            }
        }
    }

    private inner class Cluster(
        initial: List<TopBarAction>,
        private val parent: FrameLayout,
        private val alignEnd: Boolean,
    ) : AutoCloseable {
        private var actions by mutableStateOf(initial)
        val hasActions get() = actions.isNotEmpty()
        private val menu = TopBarMenuPresenter()
        val menuOpen get() = menu.request != null
        private val bounds = Rect()
        private var sizeDp by mutableStateOf(44.dp)
        private var drawn = false
        private var replacing = false
        private var nativeHidden: Boolean? = null
        private var touchWidth = 0
        private var islandWidth = 0
        private var backCenter: Int? = null
        private var backConfiguration: Configuration? = null
        private var toolbarRoot: LayoutCoordinates? = null
        val glass = GlassHostView(context, bleedDp = 32, traceName = "AM++/topBar", retainTouchStream = true).apply {
            contentAlpha = .001f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            content {
                val owner = LocalView.current
                val liveBackdrop = remember(owner) { backdrop.forToolbar(owner) { toolbarRoot } }
                CompositionLocalProvider(
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(configuration.densityDpi / 160f, configuration.fontScale),
                    LocalLayoutDirection provides if (configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                        LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    TopBarActionCluster(actions, liveBackdrop, Modifier.onGloballyPositioned {
                        toolbarRoot = it.findRootCoordinates()
                    }.drawWithContent {
                        drawContent()
                        if (!drawn && size.width > 1 && size.height > 1 && backdrop.ready) {
                            drawn = true
                            root.postInvalidateOnAnimation()
                        }
                    }, buttonSize = sizeDp, accent = accent, adaptiveForeground = adaptiveForeground,
                        menu = menu, alignEnd = alignEnd,
                        onEmpty = { releaseEmptyCluster(this@Cluster) },
                        onAction = { action ->
                            if (replacing) actions.firstOrNull { it.anchor === action.anchor && it.enabled }
                                ?.let { safely(it.onClick) }
                        },
                    )
                }
            }
            this@Cluster.parent.addView(this, FrameLayout.LayoutParams(1, 1))
            foreground(this@FragmentTopBarGlass.foreground)
        }

        fun update(next: List<TopBarAction>) {
            if (actions == next) return
            actions.forEach { old ->
                if (next.none { it.anchor === old.anchor }) old.setReplaced(false)
            }
            menu.dismissUnless { anchor -> next.any { it.anchor === anchor } }
            next.forEach { action ->
                nativeHidden?.let(action.setNativeHidden)
                action.setReplaced(replacing && action.enabled)
            }
            actions = next
        }

        fun owns(anchor: View): Boolean = replacing && actions.any { it.anchor === anchor && it.enabled }

        fun showMenu(model: TopBarMenu): Boolean = menu.show(model.anchor, model)

        fun hit(x: Float, y: Float): Boolean {
            val atRight = alignEnd != (root.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            val left = glass.translationX + if (atRight) glass.width - touchWidth else 0
            return actions.any { it.enabled } && replacing && !failurePending && x >= left && x < left + touchWidth &&
                y >= glass.translationY && y < glass.translationY + glass.height
        }

        fun position() {
            if (!hasActions) {
                touchWidth = 0
                // The host anchor can detach before the presenter receives the empty group.
                reveal(drawn && backdrop.ready && islandWidth > 0)
                return
            }
            if (actions.singleOrNull() === retainedBack && retainedBack?.enabled == false) {
                reveal(drawn && backdrop.ready)
                return
            }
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
            val available = rightEdge - leftEdge
            val button = minOf((44 * density).roundToInt(), bounds.height(),
                (minOf(bounds.width(), available) - gap * (actions.size - 1)) / actions.size)
            if (button < (30 * density).roundToInt()) {
                reveal(false, hideNative = false)
                return
            }
            touchWidth = button * actions.size + gap * (actions.size - 1)
            // Keep room for departing buttons while the material animates to its next width.
            islandWidth = maxOf(islandWidth, touchWidth).coerceAtMost(available)
            val atRight = alignEnd != (root.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            val x = if (atRight) rightEdge - islandWidth else leftEdge
            val back = actions.firstOrNull { it.icon == TopBarActionIcon.Back }?.anchor
            val centerY = if (back != null) {
                if (backConfiguration != configuration || backCenter == null) {
                    back.getLocationInWindow(position)
                    backCenter = position[1] - origin[1] + back.height / 2 - topInset
                    backConfiguration = configuration
                }
                checkNotNull(backCenter) + topInset
            } else {
                backCenter = null
                bounds.centerY()
            }
            val y = centerY - button / 2
            if (y < 0 || y + button > parent.height) {
                reveal(false, hideNative = false)
                return
            }
            sizeDp = (button / density).dp
            val params = glass.layoutParams as FrameLayout.LayoutParams
            val moved = glass.translationX != x.toFloat() || glass.translationY != y.toFloat()
            if (moved) {
                glass.translationX = x.toFloat()
                glass.translationY = y.toFloat()
            }
            if (params.width != islandWidth || params.height != button) {
                params.width = islandWidth
                params.height = button
                glass.layoutParams = params
            }
            if (moved && drawn) backdrop.invalidateConsumers()
            reveal(drawn && backdrop.ready, hideNative = true)
        }

        fun reveal(ready: Boolean, hideNative: Boolean? = null) {
            if (hideNative != null && nativeHidden != hideNative) {
                actions.forEach { it.setNativeHidden(hideNative) }
                nativeHidden = hideNative
            }
            if (replacing == ready) return
            replacing = ready
            if (!ready) menu.dismiss()
            glass.contentAlpha = if (ready) 1f else .001f
            glass.importantForAccessibility = if (ready) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            actions.forEach { it.setReplaced(ready && it.enabled) }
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
        root.removeCallbacks(releaseBack)
        retainedBack = null
        runCatching { host?.close() }.onFailure { report("Releasing toolbar observers", it) }
        host = null
        runCatching { leading?.close() }.onFailure { report("Releasing leading toolbar buttons", it) }
        leading = null
        runCatching { trailing?.close() }.onFailure { report("Releasing trailing toolbar buttons", it) }
        trailing = null
        removeOverlay()
    }

    companion object {
        private const val BACK_HANDOFF_MS = 160L

        fun attach(
            root: ViewGroup,
            backdrop: ViewBackdrop,
            moduleContext: () -> Context,
            onMenuOpened: () -> Unit = {},
        ): FragmentTopBarGlass? {
            val build = targetBuild(root.context)
            if (!AppleMusicTopBarFactory.supports(build)) return null
            return runCatching {
                val presenter = FragmentTopBarGlass(root, moduleContext(), backdrop, onMenuOpened)
                val subscription = AppleMusicTopBarFactory.install(root, presenter)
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
