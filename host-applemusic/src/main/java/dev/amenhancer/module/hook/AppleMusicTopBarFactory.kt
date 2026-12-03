package dev.amenhancer.module.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.ModuleConstants
import org.json.JSONObject
import java.util.IdentityHashMap

/** Installs host adapters before page composition and attaches one presenter to a content root. */
object AppleMusicTopBarFactory {
    private val runtimes = HashMap<Pair<ClassLoader, TargetBuild>, AppleMusicTopBarRuntime>()
    private val sessions = IdentityHashMap<ViewGroup, AppleMusicTopBarRuntime.Session>()

    private fun document(build: TargetBuild): JSONObject? =
        AppleMusicHostProfiles.find(build.packageName, build.versionName, build.versionCode)
            ?.takeIf { it.productionEnabled && it.capability("glass") && it.family == "fragment-content" }
            ?.document?.takeIf { it.has("topBarActions") }

    fun supports(build: TargetBuild): Boolean = document(build) != null

    internal fun prepare(root: ViewGroup, build: TargetBuild, owner: Any) {
        if (sessions.containsKey(root)) return
        val document = document(build) ?: return
        runCatching {
            val loader = root.context.classLoader
            val runtime = runtimes.getOrPut(loader to build) { AppleMusicTopBarRuntime(loader, document) }
            sessions[root] = runtime.prepare(root, owner) { sessions.remove(root) }
        }.onFailure { reportToolbarFailure("prepare toolbar", it) }
    }

    fun install(root: ViewGroup, presenter: TopBarActionPresenter): HostSubscription? {
        val session = sessions[root] ?: return null
        runCatching { session.bind(presenter) }.onFailure { session.close() }.getOrThrow()
        return HostSubscription { session.unbind(presenter) }
    }

    fun release(root: ViewGroup) {
        sessions[root]?.close()
    }
}

private class AppleMusicTopBarRuntime(loader: ClassLoader, document: JSONObject) {
    private val contract = AppleMusicTopBarContract(loader, document.getJSONObject("topBarActions"))
    private val playerSheetName = document.getJSONObject("fragmentChrome").getJSONObject("resources").getString("playerSheet")
    private val scope = HookRegistrationScope()
    private val sessions = IdentityHashMap<ViewGroup, Session>()
    private var composing: ButtonComposition? = null
    private var menuRequest: MenuRequest? = null

    init {
        try {
            hookButtons()
            scope.activate()
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
        document.optJSONObject("topBarMenus")?.let { menuProfile ->
            val menuScope = HookRegistrationScope()
            runCatching {
                AppleMusicTopBarMenus(
                    AppleMusicTopBarMenuContract(loader, menuProfile),
                    ::presentMenu, ::menuAnchor, ::withMenuAnchor, ::classify,
                ).install(menuScope)
                menuScope.activate()
            }.onFailure {
                menuScope.close()
                reportToolbarFailure("prepare toolbar menus", it)
            }
        }
    }

    fun prepare(root: ViewGroup, owner: Any, onClose: () -> Unit): Session =
        Session(root, owner) {
            sessions.remove(root)
            onClose()
        }.also { sessions[root] = it }

    private fun hookButtons() {
        check(ModernXposedRuntime.hookMethod(contract.button, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (sessions.isEmpty() || Looper.myLooper() != Looper.getMainLooper()) return
                param.extras["outerButton"] = composing
                composing = null
                runCatching {
                    val slot = param.args[4] ?: return
                    val label = contract.label(slot) ?: return
                    val callback = param.args[2] ?: return
                    val composer = param.args[5] ?: return
                    val owner = contract.ownerView(composer) ?: return
                    val session = sessionFor(owner)?.takeIf { it.ownsToolbar(owner) } ?: return
                    val icon = session.icon(owner.context, label, callback) ?: return
                    composing = ButtonComposition(session, owner, icon, label, callback)
                }.onFailure { reportToolbarFailure("read toolbar action", it) }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.extras.containsKey("outerButton")) composing = param.extras["outerButton"] as? ButtonComposition
            }
        }, scope))
        // The first modifier materialized within Ba.C.e belongs to its outer Box,
        // which contains both the foreground button and the native blur/background.
        check(ModernXposedRuntime.hookMethod(contract.materialize, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val action = composing ?: return
                if (action.materialized || param.throwable != null) return
                action.materialized = true
                runCatching {
                    val modifier = param.result ?: return
                    val composer = param.args[1] ?: return
                    param.result = action.session.modifier(action, contract.slotKey(composer), modifier)
                }.onFailure { reportToolbarFailure("track toolbar action", it) }
            }
        }, scope, shouldDispatch = { composing?.materialized == false && Looper.myLooper() == Looper.getMainLooper() }))
        check(ModernXposedRuntime.hookMethod(contract.clickableModifier, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val action = composing ?: return
                val entry = action.entry ?: return
                if (param.args[5] !== action.callback) return
                runCatching {
                    // Observe the same host state in composition so fallback restores native clicks.
                    if (entry.isNativeHidden()) param.result = checkNotNull(param.args[0])
                }.onFailure { reportToolbarFailure("hide native toolbar hit target", it) }
            }
        }, scope, shouldDispatch = { composing?.entry != null && Looper.myLooper() == Looper.getMainLooper() }))
    }

    private fun sessionFor(owner: View): Session? {
        var current: View? = owner
        while (current != null) {
            sessions[current]?.let { return it }
            current = current.parent as? View
        }
        return null
    }

    private fun classify(context: Context, label: String, action: Any): TopBarActionIcon? =
        currentMenuRequest()?.entry?.session?.icon(context, label, action)

    private fun menuAnchor(icon: TopBarActionIcon): View? =
        currentMenuRequest()?.takeIf { it.icon == icon }?.entry?.anchor

    private fun currentMenuRequest(): MenuRequest? {
        val request = menuRequest ?: return null
        if (request.entry.replaced && request.entry.anchor.isAttachedToWindow &&
            SystemClock.uptimeMillis() <= request.expiresAt
        ) return request
        menuRequest = null
        return null
    }

    private fun withMenuAnchor(anchor: View, icon: TopBarActionIcon, action: () -> Unit) {
        val entry = sessionFor(anchor)?.entryFor(anchor)
        if (entry?.replaced == true) armMenu(entry, icon)
        action()
    }

    private fun armMenu(entry: Entry, icon: TopBarActionIcon) {
        menuRequest = MenuRequest(entry, icon, SystemClock.uptimeMillis() + MENU_REQUEST_MS)
    }

    private fun presentMenu(
        icon: TopBarActionIcon, title: CharSequence?, items: List<TopBarMenuItem>, onDismiss: () -> Unit,
    ): Boolean {
        val request = currentMenuRequest() ?: return false
        if (request.icon != icon) return false
        menuRequest = null
        if (items.isEmpty()) return false
        return runCatching {
            request.entry.session.presenter?.showMenu(TopBarMenu(request.entry.anchor, title, items, onDismiss)) == true
        }.getOrElse {
            reportToolbarFailure("present toolbar menu", it)
            false
        }
    }

    inner class Session(private val root: ViewGroup, owner: Any, private val onClose: () -> Unit) :
        AutoCloseable, View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private val pageManager = contract.pageManager(owner)
        private val pageContainer = requireView(contract.pageContainer)
        private val playerSheet = requireView(playerSheetName)
        private var activePage: View? = null
        private val actions = IdentityHashMap<View, MutableMap<Long, Entry>>()
        private var labelConfiguration: Configuration? = null
        private var labels = emptyMap<String, TopBarActionIcon>()
        private var published = emptyList<TopBarAction>()
        private var anchors: FrameLayout? = null
        private var tree: ViewTreeObserver? = null
        private var closed = false
        private var failed = false
        private var holdForPresenter = true
        private val position = IntArray(2)
        private val ownerPosition = IntArray(2)
        private val bounds = Rect()
        private val visibleOwner = Rect()
        var presenter: TopBarActionPresenter? = null
            private set

        // Keep cold start responsive and restore native controls if glass never activates.
        private val finishPreparation = Runnable {
            if (!closed && presenter == null) runCatching {
                holdForPresenter = false
                forEachEntry { it.setNativeHidden(false) }
            }.onFailure {
                reportToolbarFailure("release toolbar preparation", it)
                close()
            }
        }

        init {
            root.addOnAttachStateChangeListener(this)
            if (root.isAttachedToWindow) onViewAttachedToWindow(root)
        }

        fun bind(presenter: TopBarActionPresenter) {
            check(this.presenter == null && !closed)
            root.removeCallbacks(finishPreparation)
            forEachEntry { it.setNativeHidden(true) }
            this.presenter = presenter
            root.invalidate()
        }

        fun unbind(presenter: TopBarActionPresenter) {
            if (this.presenter !== presenter) return
            if (menuRequest?.entry?.session === this) menuRequest = null
            this.presenter = null
            holdForPresenter = false
            published = emptyList()
            root.removeCallbacks(mountAnchors)
            runCatching {
                forEachEntry {
                    it.setReplaced(false)
                    it.setNativeHidden(false)
                }
            }.onFailure {
                reportToolbarFailure("unbind toolbar presenter", it)
                close()
            }
        }

        private fun requireView(name: String): View {
            val id = root.resources.getIdentifier(name, "id", ModuleConstants.TARGET_PACKAGE)
            return checkNotNull(root.findViewById<View>(id)) { "Toolbar host view $name missing" }
        }

        private inline fun forEachEntry(block: (Entry) -> Unit) {
            actions.values.forEach { entries -> entries.values.forEach(block) }
        }

        fun ownsToolbar(owner: View): Boolean = !contains(playerSheet, owner)

        fun icon(context: Context, label: String, action: Any): TopBarActionIcon? {
            val configuration = context.resources.configuration
            if (labelConfiguration != configuration) {
                labels = contract.labels(context)
                labelConfiguration = Configuration(configuration)
            }
            return contract.icon(labels, label, action)
        }

        fun modifier(action: ButtonComposition, key: Long, modifier: Any): Any {
            if (closed || failed) return modifier
            val entries = actions.getOrPut(action.owner) { HashMap() }
            val label = contract.actionLabel(action.owner.context, action.icon, action.label)
            val entry = entries.getOrPut(key) {
                Entry(this, root.context, action.icon, label, action.callback, holdForPresenter || presenter != null)
            }
            entry.update(action.icon, label, action.callback)
            return entry.modifier(modifier).also { action.entry = entry }
        }

        fun entryFor(anchor: View): Entry? = actions.values.asSequence()
            .flatMap { it.values.asSequence() }.firstOrNull { it.anchor === anchor }

        override fun onViewAttachedToWindow(v: View) {
            tree = root.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            if (presenter == null) root.postDelayed(finishPreparation, PREPARATION_TIMEOUT_MS)
        }

        override fun onViewDetachedFromWindow(v: View) {
            close()
        }

        override fun onPreDraw(): Boolean {
            if (!closed && !failed && presenter != null) runCatching(::publish).onFailure {
                failed = true
                reportToolbarFailure("position toolbar", it)
                root.post { close() }
            }
            return true
        }

        private fun publish() {
            if (actions.isEmpty() && published.isEmpty()) return
            val layer = anchors
            if (layer == null) {
                // Mount outside the layout traversal and let the next frame position the anchors.
                root.removeCallbacks(mountAnchors)
                root.post(mountAnchors)
                return
            }
            if (layer.width <= 0 || layer.height <= 0) return
            val primary = contract.primaryPage(pageManager)
            // A new destination can become primary before its view has completed layout.
            // Keep the outgoing page only until the incoming one can supply its own bounds.
            if (primary?.isLaidOut == true && contains(pageContainer, primary)) activePage = primary
            if (activePage?.isAttachedToWindow != true) activePage = null
            layer.getLocationInWindow(position)
            val next = ArrayList<TopBarAction>(published.size)
            val owners = actions.iterator()
            while (owners.hasNext()) {
                val (owner, entries) = owners.next()
                val alive = owner.isAttachedToWindow
                val inPage = !contains(pageContainer, owner) || activePage?.let { contains(it, owner) } == true
                val visible = alive && inPage && owner.isShown && owner.alpha > .001f && owner.getLocalVisibleRect(visibleOwner)
                if (visible) {
                    owner.getLocationInWindow(ownerPosition)
                    visibleOwner.offset(ownerPosition[0] - position[0], ownerPosition[1] - position[1])
                }
                val candidates = entries.values.iterator()
                while (candidates.hasNext()) {
                    val entry = candidates.next()
                    if (!alive || !entry.isAttached()) {
                        entry.release()
                        candidates.remove()
                    } else if (visible && entry.position(layer, position, bounds, visibleOwner)) {
                        next += entry.action
                    } else {
                        entry.setReplaced(false)
                    }
                }
                if (entries.isEmpty()) owners.remove()
            }
            if (next != published) {
                published = next
                presenter?.updateActions(next)
            }
        }

        private val mountAnchors = Runnable {
            if (!closed && !failed && anchors == null) runCatching {
                val layer = FrameLayout(root.context).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                root.addView(layer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                anchors = layer
            }.onFailure {
                reportToolbarFailure("mount toolbar anchors", it)
                close()
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            if (menuRequest?.entry?.session === this) menuRequest = null
            onClose()
            root.removeCallbacks(finishPreparation)
            root.removeCallbacks(mountAnchors)
            root.removeOnAttachStateChangeListener(this)
            tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            tree = null
            actions.values.forEach { entries -> entries.values.forEach { entry ->
                runCatching(entry::release).onFailure { reportToolbarFailure("restore toolbar action", it) }
            } }
            actions.clear()
            anchors?.let(root::removeView)
            anchors = null
            presenter?.updateActions(emptyList())
            presenter = null
            published = emptyList()
        }
    }

    inner class Entry(
        val session: Session, context: Context, icon: TopBarActionIcon, label: String, private var callback: Any,
        private var nativeHidden: Boolean,
    ) {
        val anchor = View(context)
        private val state = contract.newVisibilityState(nativeHidden)
        private var coordinates: Any? = null
        private var sourceModifier: Any? = null
        private var wrappedModifier: Any? = null
        var replaced = false
            private set
        private var released = false
        private val hideNative: (Boolean) -> Unit = ::setNativeHidden
        private val replace: (Boolean) -> Unit = ::setReplaced
        private val dispatch: () -> Unit = ::click
        var action = TopBarAction(anchor, icon, label, setNativeHidden = hideNative, setReplaced = replace, onClick = dispatch)
            private set

        fun update(icon: TopBarActionIcon, label: String, callback: Any) {
            this.callback = callback
            if (action.icon != icon || action.label != label) action = action.copy(icon = icon, label = label)
        }

        fun modifier(modifier: Any): Any {
            if (sourceModifier === modifier) return checkNotNull(wrappedModifier)
            return contract.wrap(modifier, state) { if (!released) coordinates = it }.also {
                wrappedModifier = it
                sourceModifier = modifier
            }
        }

        fun isAttached(): Boolean = coordinates?.let(contract::isAttached) ?: true

        fun position(layer: FrameLayout, origin: IntArray, bounds: Rect, visibleOwner: Rect): Boolean {
            val coordinates = coordinates ?: return false
            if (!contract.bounds(coordinates, bounds)) return false
            bounds.offset(-origin[0], -origin[1])
            if (bounds.left < 0 || bounds.top < 0 || bounds.right > layer.width || bounds.bottom > layer.height) return false
            if (!visibleOwner.contains(bounds.centerX(), bounds.centerY())) return false
            if (anchor.parent == null) {
                // This creates no Compose owner and dispatches no touch or accessibility events.
                layer.addView(anchor, FrameLayout.LayoutParams(bounds.width(), bounds.height()))
            }
            val params = anchor.layoutParams
            if (params.width != bounds.width() || params.height != bounds.height()) {
                params.width = bounds.width()
                params.height = bounds.height()
                anchor.layoutParams = params
            }
            anchor.translationX = bounds.left.toFloat()
            anchor.translationY = bounds.top.toFloat()
            return anchor.width > 0 && anchor.height > 0
        }

        fun setNativeHidden(hidden: Boolean) {
            if (nativeHidden == hidden || released) return
            contract.setNativeHidden(state, hidden)
            nativeHidden = hidden
        }

        fun isNativeHidden(): Boolean = contract.isNativeHidden(state)

        fun setReplaced(active: Boolean) {
            if (!released) replaced = active
        }

        fun release() {
            setReplaced(false)
            setNativeHidden(false)
            released = true
            coordinates = null
            (anchor.parent as? ViewGroup)?.removeView(anchor)
        }

        private fun click() {
            if (!replaced) return
            armMenu(this, action.icon)
            contract.click(callback)
        }
    }

    data class ButtonComposition(
        val session: Session, val owner: View, val icon: TopBarActionIcon, val label: String, val callback: Any,
        var materialized: Boolean = false,
        var entry: Entry? = null,
    )

    private data class MenuRequest(val entry: Entry, val icon: TopBarActionIcon, val expiresAt: Long)

    private companion object {
        const val MENU_REQUEST_MS = 2_500L
        const val PREPARATION_TIMEOUT_MS = 750L

        fun contains(parent: View, child: View): Boolean {
            var current: View? = child
            while (current != null) {
                if (current === parent) return true
                current = current.parent as? View
            }
            return false
        }
    }
}

private var nextToolbarFailureLogAt = 0L

internal fun reportToolbarFailure(action: String, error: Throwable) {
    val now = SystemClock.uptimeMillis()
    if (now < nextToolbarFailureLogAt) return
    nextToolbarFailureLogAt = now + 5_000L
    Log.w("AMPP-TopBarGlass", "Could not $action", error)
    runCatching { ModernXposedRuntime.log("Could not $action", error) }
}
