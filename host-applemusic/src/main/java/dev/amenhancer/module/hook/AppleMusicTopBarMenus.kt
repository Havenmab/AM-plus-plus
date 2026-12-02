package dev.amenhancer.module.hook

import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.PopupWindow
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap

internal class AppleMusicTopBarMenus(
    private val contract: AppleMusicTopBarMenuContract,
    private val present: (TopBarActionIcon, CharSequence?, List<TopBarMenuItem>, () -> Unit) -> Boolean,
    private val anchorView: () -> View?,
    private val withMenuAnchor: (View, TopBarActionIcon, () -> Unit) -> Unit,
    private val classifyAction: (Context, String, Any) -> TopBarActionIcon?,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val replacedDialogs = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val playlistSortSelections = IdentityHashMap<Any, Int>()
    private var pendingPlaylistSort: Int? = null
    private var nextErrorLog = 0L

    fun install(scope: HookRegistrationScope) {
        install(scope, contract.presentComposeSheet, ::showComposeMenu)
        install(scope, contract.presentLibraryPopup, ::showLibraryPopup)
        install(scope, contract.presentComposeDropdown, ::showComposeDropdown)
        installDialogCapture(scope, contract.createShareView, ::showShare)
        installDialogCapture(scope, contract.createMoreView, ::showMore)
        installPlaylistSort(scope)
        installDialogLifecycle(scope)
        scope.onClose {
            mainHandler.post {
                playlistSortSelections.clear()
                replacedDialogs.toList().forEach(::dismissDialog)
            }
        }
    }

    private fun install(
        scope: HookRegistrationScope,
        method: Method,
        show: (Array<Any?>) -> Boolean,
    ) {
        val hook = object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() != Looper.getMainLooper()) return
                runCatching {
                    if (show(param.args)) param.result = null
                }.onFailure { reportFailure("show menu", it) }
            }
        }
        check(ModernXposedRuntime.hookMethod(method, hook, scope)) { "Top bar menu hook refused for $method" }
    }

    private fun showComposeMenu(args: Array<Any?>): Boolean {
        val context = anchorView()?.context ?: return false
        val slot = args.getOrNull(contract.composeContentArgument) ?: return false
        if (!contract.composeMenuContent.declaringClass.isInstance(slot)) return false
        val content = contract.composeMenuContent.get(slot) ?: return false
        if (content.javaClass != contract.composeViewModel.declaringClass) return false
        val model = contract.composeViewModel.get(content) ?: return false
        if (!contract.getSortOptions.declaringClass.isInstance(model)) return false
        val state = contract.composeMenuState.get(null) ?: return false
        val menuId = contract.getMenuState.invoke(state)
        val (icon, rows) = when (menuId) {
            contract.actionFilter -> TopBarActionIcon.Filter to filterRows(context, content, model)
            contract.actionSort -> TopBarActionIcon.Sort to sortRows(context, content, model)
            else -> return false
        }
        if (rows.isEmpty() || !present(icon, null, rows) {}) return false
        // The host composable is still on the stack. Reset its open state after composition.
        mainHandler.post {
            runCatching {
                if (contract.getMenuState.invoke(state) == menuId) contract.setMenuState.invoke(state, null)
            }.onFailure { reportFailure("close library sheet", it) }
        }
        return true
    }

    private fun sortRows(context: Context, content: Any, model: Any): List<TopBarMenuItem> {
        val action = contract.composeSortAction.get(content) ?: return emptyList()
        val options = contract.getSortOptions.invoke(model) as? List<*> ?: return emptyList()
        val position = (contract.getSelectedSort.invoke(model) as Int).coerceIn(1, contract.getSortLabel.declaringClass.enumConstants.size)
        return options.map { row ->
            val option = checkNotNull(row)
            val label = context.getText(contract.getSortLabel.invoke(option) as Int)
            TopBarMenuItem(label, selected = contract.getSortPosition.invoke(option) == position) {
                dispatchSelection(action, option)
            }
        }
    }

    private fun filterRows(context: Context, content: Any, model: Any): List<TopBarMenuItem> {
        val action = contract.composeFilterAction.get(content) ?: return emptyList()
        val allItemsLabel = contract.getAllItemsLabel.invoke(model) as? Int ?: return emptyList()
        val favoritesSelected = contract.isFavoritesSelected.invoke(model) as Boolean
        return listOf(
            TopBarMenuItem(context.getText(allItemsLabel), selected = !favoritesSelected) {
                dispatchSelection(action, contract.allItems)
            },
            TopBarMenuItem(context.getText(contract.favoritesLabel), TopBarActionIcon.Favorite, selected = favoritesSelected) {
                dispatchSelection(action, contract.favorites)
            },
        )
    }

    private fun dispatchSelection(action: Any, option: Any) {
        runCatching { contract.invokeSelection.invoke(action, option) }
            .onFailure { reportFailure("select library option", it) }
    }

    private fun showLibraryPopup(args: Array<Any?>): Boolean {
        val context = anchorView()?.context ?: return false
        val callback = args.getOrNull(3) ?: return false
        if (callback.javaClass != contract.clickLibraryRow.declaringClass) return false
        val rows = args.getOrNull(2) as? List<*> ?: return false
        if (rows.isEmpty()) return false
        val items = rows.map { nativeRow ->
            val row = checkNotNull(nativeRow)
            val label = contract.libraryRowLabel.get(row) as? CharSequence ?: return false
            val id = contract.libraryRowId.getInt(row)
            val icon = TopBarActionIcon.Favorite.takeIf { id == contract.favorites }
            TopBarMenuItem(label, icon, selected = contract.libraryRowSelected.getBoolean(row)) {
                runCatching {
                    // The verified callback uses this window only to dismiss it after dispatch.
                    contract.clickLibraryRow.invoke(callback, row, PopupWindow(context))
                }.onFailure { reportFailure("select library option", it) }
            }
        }
        return present(TopBarActionIcon.Sort, null, items) {}
    }

    private fun showComposeDropdown(args: Array<Any?>): Boolean {
        val anchor = anchorView() ?: return false
        val state = args.getOrNull(0) ?: return false
        val slot = args.getOrNull(2) ?: return false
        val content = contract.composeMenuContent.get(slot) ?: return false
        if (contract.isDropdownExpanded.invoke(state) != true) return false
        val library = content.javaClass == contract.libraryDropdownRows.declaringClass
        val rows = when (content.javaClass) {
            contract.libraryDropdownRows.declaringClass -> (contract.libraryDropdownRows.get(content) as? List<*>).orEmpty()
            contract.dropdownRows.declaringClass -> contract.dropdownRows.get(content) as? List<*> ?: return false
            else -> return false
        }
        val items = rows.mapTo(ArrayList()) { row ->
            val label = contract.dropdownRowLabel.get(row) as? String ?: return false
            val action = contract.dropdownRowAction.get(row) ?: return false
            val icon = classifyAction(anchor.context, label, action)
            TopBarMenuItem(label, icon) {
                runCatching {
                    dispatchAnchored(anchor, icon) { contract.invokeDropdownAction.invoke(action) }
                }.onFailure { reportFailure("select toolbar dropdown item", it) }
            }
        }
        if (library) appendLibrarySettings(content, items)
        if (items.isEmpty() || !present(TopBarActionIcon.More, null, items) {}) return false
        mainHandler.post {
            runCatching { contract.setDropdownExpanded.invoke(state, false) }
                .onFailure { reportFailure("close toolbar dropdown", it) }
        }
        return true
    }

    private fun appendLibrarySettings(content: Any, items: MutableList<TopBarMenuItem>) {
        val context = contract.libraryDropdownContext.get(content) as Context
        fun add(label: Int, icon: TopBarActionIcon, action: Int) {
            items += TopBarMenuItem(context.getText(label), icon) {
                runCatching { contract.navigateLibraryDropdown.invoke(null, context, action, null, true) }
                    .onFailure { reportFailure("open library setting", it) }
            }
        }
        add(contract.settingsLabel, TopBarActionIcon.Settings, contract.settingsAction)
        if (contract.libraryDropdownAccount.getBoolean(content)) {
            add(contract.accountSettingsLabel, TopBarActionIcon.Account, contract.accountSettingsAction)
        }
        if (context.resources.getBoolean(contract.debugSettingsEnabled)) {
            add(contract.debugSettingsLabel, TopBarActionIcon.Settings, contract.debugSettingsAction)
        }
    }

    private fun installDialogCapture(
        scope: HookRegistrationScope,
        method: Method,
        show: (Any, View) -> Unit,
    ) {
        val hook = object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject ?: return
                if (Looper.myLooper() != Looper.getMainLooper() || fragment.javaClass != method.declaringClass) return
                val anchor = anchorView() ?: return
                if (param.throwable != null || param.result !is View) return
                runCatching { show(fragment, anchor) }.onFailure { reportFailure("show action sheet", it) }
            }
        }
        check(ModernXposedRuntime.hookMethod(method, hook, scope)) { "Top bar action sheet hook refused for $method" }
    }

    private fun installDialogLifecycle(scope: HookRegistrationScope) {
        val hook = object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject ?: return
                if (Looper.myLooper() != Looper.getMainLooper() || fragment !in replacedDialogs) return
                runCatching {
                    val dialog = contract.fragmentDialog.get(fragment) as? Dialog ?: return
                    // Preserve the native Fragment and its callbacks while skipping Dialog.show().
                    param.extras[DIALOG_EXTRA] = dialog
                    contract.fragmentDialog.set(fragment, null)
                }.onFailure { reportFailure("suppress action sheet window", it) }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val dialog = param.extras[DIALOG_EXTRA] as? Dialog ?: return
                val fragment = param.thisObject ?: return
                runCatching {
                    contract.fragmentDialog.set(fragment, dialog)
                    val selection = playlistSortSelections.remove(fragment) ?: return
                    mainHandler.post { applyPlaylistSort(fragment, selection) }
                }.onFailure { reportFailure("restore action sheet dialog", it) }
            }
        }
        check(ModernXposedRuntime.hookMethod(contract.startDialog, hook, scope)) { "Top bar dialog lifecycle hook refused" }
    }

    private fun installPlaylistSort(scope: HookRegistrationScope) {
        val sortDialogClass = contract.getPlaylistSortModel.declaringClass
        val show = object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject ?: return
                if (param.throwable != null || fragment.javaClass != sortDialogClass) return
                val selection = pendingPlaylistSort ?: return
                playlistSortSelections[fragment] = selection
                replacedDialogs.add(fragment)
            }
        }
        check(ModernXposedRuntime.hookMethod(contract.showDialog, show, scope,
            shouldDispatch = { pendingPlaylistSort != null && Looper.myLooper() == Looper.getMainLooper() }))
        val destroy = object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                param.thisObject?.let(::releasePlaylistSort)
            }
        }
        check(ModernXposedRuntime.hookMethod(contract.destroyPlaylistSortView, destroy, scope))
    }

    private fun releasePlaylistSort(fragment: Any) {
        playlistSortSelections.remove(fragment)
        replacedDialogs.remove(fragment)
    }

    private fun applyPlaylistSort(fragment: Any, selection: Int) {
        if (fragment !in replacedDialogs) return
        runCatching {
            val model = checkNotNull(contract.getPlaylistSortModel.invoke(fragment))
            contract.setPlaylistSortSelection.invoke(model, selection)
            contract.dispatchPlaylistSortSelection.invoke(model, contract.playlistSortCloseEvent)
        }.onFailure {
            reportFailure("apply playlist sorting", it)
            dismissDialog(fragment)
        }
    }

    private fun showShare(fragment: Any, anchor: View) {
        val binding = contract.shareBinding.get(fragment) ?: return
        val recycler = contract.shareRecycler.get(binding) ?: return
        val controller = contract.epoxyController.get(recycler) ?: return
        val data = contract.getCurrentData.invoke(controller) ?: return
        val callback = contract.shareCallback.get(controller) ?: return
        val header = contract.shareHeaderId.get(null)
        val rowCount = contract.getShareRowCount.invoke(data) as Int
        var title: CharSequence? = null
        val items = ArrayList<TopBarMenuItem>(rowCount)
        for (index in 0 until rowCount) {
            val row = contract.getShareRow.invoke(data, index) ?: return
            val id = contract.getCollectionId.invoke(row)
            val label = contract.getCollectionTitle.invoke(row) as? CharSequence ?: return
            if (id == header) {
                title = label
                continue
            }
            val icon = when (id) {
                "copyLink" -> TopBarActionIcon.Copy
                "moreOptions" -> TopBarActionIcon.More
                else -> null
            }
            items += TopBarMenuItem(label, icon) {
                dispatchRow(fragment, contract.clickShareRow, callback, index, anchor, row)
            }
        }
        showDialogMenu(fragment, TopBarActionIcon.Share, title, items)
    }

    private fun showMore(fragment: Any, anchor: View) {
        val model = contract.moreViewModel.get(fragment) ?: return
        val data = contract.getActionData.invoke(model) ?: return
        val callback = contract.moreCallback.get(fragment) ?: return
        val subject = contract.moreSubject.get(data) ?: return
        val actions = contract.moreActions.get(data) as? List<*> ?: return
        val shortcuts = (contract.moreShortcuts.get(data) as? List<*>).orEmpty()
        val title = contract.getCollectionTitle.invoke(subject) as? CharSequence
        val type = contract.getCollectionType.invoke(subject) as Int
        val firstAction = if (type in 55..58) 0 else 1
        val items = ArrayList<TopBarMenuItem>(actions.size + shortcuts.size)
        for ((index, action) in (actions + shortcuts).withIndex()) {
            val row = contract.buildActionRow.invoke(data, anchor.context, action, subject) ?: return
            val label = contract.getCollectionTitle.invoke(row) as? CharSequence ?: return
            val icon = actionIcon(action)
            val enabled = contract.isActionEnabled.invoke(row) as Boolean
            val dispatch = {
                dispatchRow(fragment, contract.clickActionRow, callback, firstAction + index, anchor, row)
            }
            items += TopBarMenuItem(
                label = label,
                icon = icon,
                selected = contract.isActionSelected.invoke(row) as Boolean,
                enabled = enabled,
                children = if (enabled && icon == TopBarActionIcon.Sort) {
                    playlistSortRows(anchor.context, callback, dispatch)
                } else emptyList(),
            ) {
                dispatchAnchored(anchor, icon, dispatch)
            }
        }
        showDialogMenu(fragment, TopBarActionIcon.More, title, items)
    }

    private fun playlistSortRows(context: Context, callback: Any, dispatch: () -> Unit): List<TopBarMenuItem> {
        return runCatching {
            // The native Sort action passes the callback's subject to the sort fragment.
            val subject = contract.actionCallbackSubject.get(callback) ?: return emptyList()
            val entity = contract.toMediaEntity.invoke(null, subject) ?: return emptyList()
            val attributes = contract.getLibraryAttributes.invoke(entity)
            val selected = if (contract.getPlaylistSortDescriptor.declaringClass.isInstance(attributes)) {
                contract.getPlaylistSortDescriptor.invoke(attributes) as Int
            } else null
            contract.getPlaylistSortOption.declaringClass.enumConstants.map { option ->
                val descriptor = contract.getPlaylistSortOption.invoke(option) as Int
                val label = context.getText(contract.getPlaylistSortLabel.invoke(option) as Int)
                TopBarMenuItem(label, selected = descriptor == selected) {
                    // The native fragment applies ascending/descending and refreshes the playlist.
                    pendingPlaylistSort = descriptor
                    try {
                        dispatch()
                    } finally {
                        pendingPlaylistSort = null
                    }
                }
            }
        }.getOrElse {
            reportFailure("read playlist sorting", it)
            emptyList()
        }
    }

    private fun actionIcon(action: Any?): TopBarActionIcon? = when ((action as? Enum<*>)?.name) {
        "SHARE_ALBUM", "SHARE_PLAYLIST", "SHARE_SONG" -> TopBarActionIcon.Share
        "SORT_PLAYLIST" -> TopBarActionIcon.Sort
        "FAVORITE_ITEM", "UNDO_FAVORITE_ITEM" -> TopBarActionIcon.Favorite
        "DOWNLOAD" -> TopBarActionIcon.Download
        "ADD_TO_LIBRARY", "ADD_TO_PLAYLIST" -> TopBarActionIcon.Add
        "EDIT_PLAYLIST" -> TopBarActionIcon.Edit
        "DELETE_FROM_LIBRARY", "REMOVE", "REMOVE_DOWNLOAD", "REMOVE_FROM_PLAYLIST" -> TopBarActionIcon.Remove
        "MANAGE_COLLABORATION", "START_COLLABORATION" -> TopBarActionIcon.Collaborate
        "PIN_ALBUM", "PIN_ARTIST", "PIN_PLAYLIST", "PIN_SONG", "PIN_VIDEO" -> TopBarActionIcon.Pin
        else -> null
    }

    private fun dispatchAnchored(anchor: View, icon: TopBarActionIcon?, action: () -> Unit) {
        when (icon) {
            TopBarActionIcon.Filter, TopBarActionIcon.Sort, TopBarActionIcon.Share, TopBarActionIcon.More ->
                withMenuAnchor(anchor, icon, action)
            else -> action()
        }
    }

    private fun showDialogMenu(
        fragment: Any,
        icon: TopBarActionIcon,
        title: CharSequence?,
        items: List<TopBarMenuItem>,
    ) {
        if (items.isEmpty() || contract.fragmentDialog.get(fragment) !is Dialog) return
        if (present(icon, title, items) { mainHandler.post { dismissDialog(fragment) } }) {
            replacedDialogs.add(fragment)
        }
    }

    private fun dispatchRow(fragment: Any, method: Method, callback: Any, index: Int, anchor: View, row: Any) {
        runCatching {
            if (contract.isFragmentAdded.invoke(fragment) == true) method.invoke(callback, index, anchor, row)
        }.onFailure { reportFailure("select action sheet row", it) }
    }

    private fun dismissDialog(fragment: Any) {
        if (!replacedDialogs.remove(fragment)) return
        runCatching {
            if (contract.isFragmentAdded.invoke(fragment) != true) return
            val dismiss = if (contract.isFragmentStateSaved.invoke(fragment) == true) {
                contract.dismissDialogAllowingStateLoss
            } else contract.dismissDialog
            dismiss.invoke(fragment)
        }.onFailure { reportFailure("close action sheet", it) }
    }

    private fun reportFailure(operation: String, error: Throwable) {
        val now = SystemClock.uptimeMillis()
        if (now < nextErrorLog) return
        nextErrorLog = now + 5_000L
        Log.w("AMPP-TopBar", "Could not $operation", error)
    }

    private companion object {
        const val DIALOG_EXTRA = "topBarActionSheetDialog"
    }
}
