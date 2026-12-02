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
    private val anchorView: (TopBarActionIcon) -> View?,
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
        installDialogCapture(scope, contract.createShareView, TopBarActionIcon.Share, ::showShare)
        installDialogCapture(scope, contract.createMoreView, TopBarActionIcon.More, ::showMore)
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
        val content = args.getOrNull(contract.composeSheetContentArgument) ?: return false
        if (content.javaClass != contract.composeViewModel.declaringClass) return false
        val state = contract.composeMenuState.get(null) ?: return false
        val menuId = contract.getMenuState.invoke(state)
        val icon = when (menuId) {
            contract.actionFilter -> TopBarActionIcon.Filter
            contract.actionSort -> TopBarActionIcon.Sort
            else -> return false
        }
        val context = anchorView(icon)?.context ?: return false
        val rows = runCatching {
            val model = contract.getSortOptions.declaringClass.cast(checkNotNull(contract.composeViewModel.get(content)))
            if (icon == TopBarActionIcon.Filter) filterRows(context, content, model) else sortRows(context, content, model)
        }.onFailure { reportFailure("read library sheet options", it) }.getOrDefault(emptyList())
        present(icon, null, rows) {}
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
            TopBarMenuItem(label, sortOptionIcon(option), selected = contract.getSortPosition.invoke(option) == position) {
                dispatchSelection(action, option)
            }
        }
    }

    private fun filterRows(context: Context, content: Any, model: Any): List<TopBarMenuItem> {
        val action = contract.composeFilterAction.get(content) ?: return emptyList()
        val allItemsLabel = contract.getAllItemsLabel.invoke(model) as? Int ?: return emptyList()
        val favoritesSelected = contract.isFavoritesSelected.invoke(model) as Boolean
        return listOf(
            TopBarMenuItem(
                context.getText(allItemsLabel),
                allItemsIcon(context.resources.getResourceEntryName(allItemsLabel)),
                selected = !favoritesSelected,
            ) {
                dispatchSelection(action, contract.allItems)
            },
            TopBarMenuItem(context.getText(contract.favoritesLabel), TopBarActionIcon.Favorite, selected = favoritesSelected) {
                dispatchSelection(action, contract.favorites)
            },
        )
    }

    private fun allItemsIcon(resourceName: String): TopBarActionIcon? = when (resourceName) {
        "all_playlists", "library_filter_all_made_for_you" -> TopBarActionIcon.Playlist
        "library_filter_all_albums", "library_filter_all_compilations" -> TopBarActionIcon.Album
        "library_filter_all_artists" -> TopBarActionIcon.Artist
        "library_filter_all_music_videos" -> TopBarActionIcon.Video
        "library_filter_all_songs" -> TopBarActionIcon.Song
        else -> null
    }

    private fun sortOptionIcon(option: Any): TopBarActionIcon? = when ((option as? Enum<*>)?.name) {
        "TITLE", "BY_TITLE" -> TopBarActionIcon.Title
        "ARTIST", "BY_ARTIST" -> TopBarActionIcon.Artist
        "ALBUM" -> TopBarActionIcon.Album
        "PLAYLIST_ORDER", "BY_PLAYLIST_TYPE" -> TopBarActionIcon.Playlist
        "RELEASE_DATE", "BY_OLDEST_FIRST", "BY_NEWEST_FIRST" -> TopBarActionIcon.Calendar
        "BY_RECENTLY_ADDED", "BY_RECENTLY_PLAYED", "BY_RECENTLY_UPDATED" -> TopBarActionIcon.Recent
        "BY_RECENTLY_DOWNLOADED" -> TopBarActionIcon.Download
        else -> null
    }

    private fun dispatchSelection(action: Any, option: Any) {
        runCatching { contract.invokeSelection.invoke(action, option) }
            .onFailure { reportFailure("select library option", it) }
    }

    private fun showLibraryPopup(args: Array<Any?>): Boolean {
        val icon = TopBarActionIcon.Sort
        val context = anchorView(icon)?.context ?: return false
        val callback = args.getOrNull(3) ?: return false
        if (callback.javaClass != contract.clickLibraryRow.declaringClass) return false
        val items = runCatching {
            val rows = args[2] as List<*>
            rows.map { nativeRow ->
                val row = checkNotNull(nativeRow)
                val label = contract.libraryRowLabel.get(row) as CharSequence
                val rowIcon = when (contract.libraryRowId.getInt(row)) {
                    contract.favorites -> TopBarActionIcon.Favorite
                    contract.allItems -> TopBarActionIcon.Song
                    else -> null
                }
                TopBarMenuItem(label, rowIcon, selected = contract.libraryRowSelected.getBoolean(row)) {
                    runCatching {
                        // The verified callback uses this window only to dismiss it after dispatch.
                        contract.clickLibraryRow.invoke(callback, row, PopupWindow(context))
                    }.onFailure { reportFailure("select library option", it) }
                }
            }
        }.onFailure { reportFailure("read library popup options", it) }.getOrDefault(emptyList())
        present(icon, null, items) {}
        return true
    }

    private fun showComposeDropdown(args: Array<Any?>): Boolean {
        val anchor = anchorView(TopBarActionIcon.More) ?: return false
        val state = args.getOrNull(0) ?: return false
        val slot = args.getOrNull(2) ?: return false
        val content = contract.composeMenuContent.get(slot) ?: return false
        if (contract.isDropdownExpanded.invoke(state) != true) return false
        val rowsField = when (content.javaClass) {
            contract.libraryDropdownRows.declaringClass -> contract.libraryDropdownRows
            contract.dropdownRows.declaringClass -> contract.dropdownRows
            else -> return false
        }
        val items = runCatching {
            val rows = (rowsField.get(content) as? List<*>).orEmpty()
            rows.mapTo(ArrayList()) { row ->
                val label = contract.dropdownRowLabel.get(row) as String
                val action = checkNotNull(contract.dropdownRowAction.get(row))
                val icon = classifyAction(anchor.context, label, action)
                TopBarMenuItem(label, icon) {
                    runCatching {
                        dispatchAnchored(anchor, icon) { contract.invokeDropdownAction.invoke(action) }
                    }.onFailure { reportFailure("select toolbar dropdown item", it) }
                }
            }.also { menuItems ->
                if (rowsField === contract.libraryDropdownRows) appendLibrarySettings(content, menuItems)
            }
        }.onFailure { reportFailure("read toolbar dropdown options", it) }.getOrDefault(emptyList())
        present(TopBarActionIcon.More, null, items) {}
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
        icon: TopBarActionIcon,
        show: (Any, View) -> Boolean,
    ) {
        val hook = object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject ?: return
                if (Looper.myLooper() != Looper.getMainLooper() || fragment.javaClass != method.declaringClass) return
                val anchor = anchorView(icon) ?: return
                if (param.throwable != null || param.result !is View) return
                replacedDialogs.add(fragment)
                val shown = runCatching { show(fragment, anchor) }.getOrElse {
                    reportFailure("show action sheet", it)
                    false
                }
                if (!shown) {
                    present(icon, null, emptyList()) {}
                    mainHandler.post { dismissDialog(fragment) }
                }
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

    private fun showShare(fragment: Any, anchor: View): Boolean {
        val binding = contract.shareBinding.get(fragment) ?: return false
        val recycler = contract.shareRecycler.get(binding) ?: return false
        val controller = contract.epoxyController.get(recycler) ?: return false
        val data = contract.getCurrentData.invoke(controller) ?: return false
        val callback = contract.shareCallback.get(controller) ?: return false
        val header = contract.shareHeaderId.get(null)
        val rowCount = contract.getShareRowCount.invoke(data) as Int
        var title: CharSequence? = null
        val items = ArrayList<TopBarMenuItem>(rowCount)
        for (index in 0 until rowCount) {
            val row = contract.getShareRow.invoke(data, index) ?: return false
            val id = contract.getCollectionId.invoke(row)
            val label = contract.getCollectionTitle.invoke(row) as? CharSequence ?: return false
            if (id == header) {
                title = label
                continue
            }
            val icon = when (id) {
                "copyLink" -> TopBarActionIcon.Copy
                "moreOptions" -> TopBarActionIcon.More
                "messages", "default.sms" -> TopBarActionIcon.Message
                else -> null
            }
            items += TopBarMenuItem(label, icon) {
                dispatchRow(fragment, contract.clickShareRow, callback, index, anchor, row)
            }
        }
        return showDialogMenu(fragment, TopBarActionIcon.Share, title, items)
    }

    private fun showMore(fragment: Any, anchor: View): Boolean {
        val model = contract.moreViewModel.get(fragment) ?: return false
        val data = contract.getActionData.invoke(model) ?: return false
        val callback = contract.moreCallback.get(fragment) ?: return false
        val subject = contract.moreSubject.get(data) ?: return false
        val actions = contract.moreActions.get(data) as? List<*> ?: return false
        val shortcuts = (contract.moreShortcuts.get(data) as? List<*>).orEmpty()
        val title = contract.getCollectionTitle.invoke(subject) as? CharSequence
        val type = contract.getCollectionType.invoke(subject) as Int
        val firstAction = if (type in 55..58) 0 else 1
        val items = ArrayList<TopBarMenuItem>(actions.size + shortcuts.size)
        for ((index, action) in (actions + shortcuts).withIndex()) {
            val row = contract.buildActionRow.invoke(data, anchor.context, action, subject) ?: return false
            val label = contract.getCollectionTitle.invoke(row) as? CharSequence ?: return false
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
        return showDialogMenu(fragment, TopBarActionIcon.More, title, items)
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
                TopBarMenuItem(label, sortOptionIcon(option), selected = descriptor == selected) {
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

    private fun actionIcon(action: Any?): TopBarActionIcon? {
        val name = (action as? Enum<*>)?.name ?: return null
        return when {
            name.startsWith("SHARE_") || name == "LOAD_AND_SHARE_LYRICS" -> TopBarActionIcon.Share
            name.startsWith("REPORT_") || name == "QUERY_CONTEXT_REPORT_A_CONCERN" -> TopBarActionIcon.Report
            name.startsWith("UNPIN_") -> TopBarActionIcon.Unpin
            name.startsWith("PIN_") -> TopBarActionIcon.Pin
            name == "SHOW_ARTIST" || name == "GO_TO_ARTIST_CONCERT" -> TopBarActionIcon.Artist
            name.startsWith("SHOW_") -> TopBarActionIcon.Show
            name.startsWith("HIDE_") -> TopBarActionIcon.Hide
            name.startsWith("EDIT_") -> TopBarActionIcon.Edit
            else -> when (name) {
                "SORT_PLAYLIST" -> TopBarActionIcon.Sort
                "FAVORITE_ITEM", "LOVE", "PLAY_MORE_LIKE_THIS" -> TopBarActionIcon.Favorite
                "UNDO_FAVORITE_ITEM" -> TopBarActionIcon.StarFilled
                "SUGGEST_LESS", "UNDO_SUGGEST_LESS", "DISLIKE", "PLAY_LESS_LIKE_THIS" -> TopBarActionIcon.SuggestLess
                "DOWNLOAD" -> TopBarActionIcon.Download
                "REMOVE_DOWNLOAD" -> TopBarActionIcon.RemoveDownload
                "ADD_TO_LIBRARY", "ADD_TO_PLAYLIST" -> TopBarActionIcon.Add
                "DELETE_FROM_LIBRARY", "REMOVE", "REMOVE_FROM_PLAYLIST", "REMOVE_USER" -> TopBarActionIcon.Remove
                "MANAGE_COLLABORATION", "START_COLLABORATION", "FOLLOW_PROFILE" -> TopBarActionIcon.Collaborate
                "PLAY_NEXT" -> TopBarActionIcon.PlayNext
                "ADD_TO_QUEUE" -> TopBarActionIcon.AddToQueue
                "CREATE_STATION", "PLAY_ARTIST_STATION_CONCERT" -> TopBarActionIcon.Radio
                "VIEW_SONG_CREDITS" -> TopBarActionIcon.Credits
                "SLEEP_TIMER" -> TopBarActionIcon.Recent
                "ADD_TO_CALENDAR_CONCERT", "LIVE_STATION_VIEW_SCHEDULE" -> TopBarActionIcon.Calendar
                else -> null
            }
        }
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
    ): Boolean = present(icon, title, items) { mainHandler.post { dismissDialog(fragment) } }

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
