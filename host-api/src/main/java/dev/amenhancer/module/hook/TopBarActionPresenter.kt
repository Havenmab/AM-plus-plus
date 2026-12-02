package dev.amenhancer.module.hook

import android.view.View

enum class TopBarActionIcon {
    Back, More, Share, List, Grid, Filter, Sort, Copy, Add, Favorite, Download, Remove, Edit,
    Collaborate, Pin, Search, Check, Sidebar, Settings, Account, NewPlaylist,
    Song, Artist, Album, Playlist, Video, Title, Calendar, Recent, PlayNext, AddToQueue, Report,
    SuggestLess, StarFilled, Unpin, Message, Radio, Credits, RemoveDownload, Show, Hide,
}

/** The attached anchor represents the host control bounds and tracks its placement. */
data class TopBarAction(
    val anchor: View,
    val icon: TopBarActionIcon,
    val label: CharSequence?,
    val enabled: Boolean = true,
    val setNativeHidden: (Boolean) -> Unit = {},
    val setReplaced: (Boolean) -> Unit = {},
    val onClick: () -> Unit,
)

data class TopBarMenu(
    val anchor: View,
    val title: CharSequence?,
    val items: List<TopBarMenuItem>,
    val onDismiss: () -> Unit = {},
)

data class TopBarMenuItem(
    val label: CharSequence,
    val icon: TopBarActionIcon? = null,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val children: List<TopBarMenuItem> = emptyList(),
    val onClick: () -> Unit,
)

interface TopBarActionPresenter {
    /** Replaces the previous actions for this surface. An empty list releases all anchors. */
    fun updateActions(actions: List<TopBarAction>)

    /** Reports whether the presenter has taken ownership of the supplied menu. */
    fun showMenu(menu: TopBarMenu): Boolean
}
