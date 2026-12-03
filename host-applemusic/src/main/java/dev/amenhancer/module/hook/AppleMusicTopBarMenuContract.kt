package dev.amenhancer.module.hook

import org.json.JSONObject

/** Apple Music menu members resolved from its exact host profile. */
internal class AppleMusicTopBarMenuContract(loader: ClassLoader, names: JSONObject) {
    private val members = FragmentProfileMembers(
        loader, names.getJSONObject("members"), "topBarMenus.members",
        FragmentMemberRequirements(
            methods = setOf(
                "presentComposeSheet", "getMenuState", "setMenuState", "getSortOptions", "getSelectedSort",
                "getSortLabel", "getSortPosition", "getAllItemsLabel", "isFavoritesSelected", "invokeSelection",
                "presentLibraryPopup", "clickLibraryRow",
                "createShareView", "createMoreView", "startDialog", "dismissDialog", "dismissDialogAllowingStateLoss",
                "isFragmentAdded", "isFragmentStateSaved", "getShareRowCount",
                "getShareRow", "clickShareRow", "getActionData", "buildActionRow", "clickActionRow",
                "getCollectionId", "getCollectionTitle", "getCollectionType", "isActionEnabled",
                "isActionSelected", "getCurrentData",
                "presentComposeDropdown", "isDropdownExpanded", "setDropdownExpanded", "invokeDropdownAction",
                "navigateLibraryDropdown",
                "toMediaEntity", "getLibraryAttributes", "getPlaylistSortDescriptor", "getPlaylistSortOption",
                "getPlaylistSortLabel", "showDialog", "getPlaylistSortModel",
                "setPlaylistSortSelection", "dispatchPlaylistSortSelection", "destroyPlaylistSortView",
            ),
            fields = setOf(
                "composeMenuState", "composeMenuContent", "composeViewModel", "composeSortAction",
                "composeFilterAction", "libraryRowLabel", "libraryRowId", "libraryRowSelected",
                "fragmentDialog", "shareBinding", "shareRecycler", "epoxyController", "shareCallback",
                "shareHeaderId", "moreViewModel", "moreCallback", "moreSubject", "moreActions", "moreShortcuts",
                "actionCallbackSubject",
                "dropdownRows", "dropdownRowLabel", "dropdownRowAction",
                "libraryDropdownRows", "libraryDropdownContext", "libraryDropdownAccount",
            ),
        ),
    )

    val presentComposeSheet = members.method("presentComposeSheet")
    val getMenuState = members.method("getMenuState")
    val setMenuState = members.method("setMenuState")
    val getSortOptions = members.method("getSortOptions")
    val getSelectedSort = members.method("getSelectedSort")
    val getSortLabel = members.method("getSortLabel")
    val getSortPosition = members.method("getSortPosition")
    val getAllItemsLabel = members.method("getAllItemsLabel")
    val isFavoritesSelected = members.method("isFavoritesSelected")
    val invokeSelection = members.method("invokeSelection")
    val presentLibraryPopup = members.method("presentLibraryPopup")
    val clickLibraryRow = members.method("clickLibraryRow")
    val presentComposeDropdown = members.method("presentComposeDropdown")
    val isDropdownExpanded = members.method("isDropdownExpanded")
    val setDropdownExpanded = members.method("setDropdownExpanded")
    val invokeDropdownAction = members.method("invokeDropdownAction")
    val navigateLibraryDropdown = members.method("navigateLibraryDropdown")

    val composeMenuState = members.field("composeMenuState")
    val composeMenuContent = members.field("composeMenuContent")
    val composeViewModel = members.field("composeViewModel")
    val composeSortAction = members.field("composeSortAction")
    val composeFilterAction = members.field("composeFilterAction")
    val libraryRowLabel = members.field("libraryRowLabel")
    val libraryRowId = members.field("libraryRowId")
    val libraryRowSelected = members.field("libraryRowSelected")
    val dropdownRows = members.field("dropdownRows")
    val dropdownRowLabel = members.field("dropdownRowLabel")
    val dropdownRowAction = members.field("dropdownRowAction")
    val libraryDropdownRows = members.field("libraryDropdownRows")
    val libraryDropdownContext = members.field("libraryDropdownContext")
    val libraryDropdownAccount = members.field("libraryDropdownAccount")

    val composeSheetContentArgument = names.getInt("composeSheetContentArgument").also { index ->
        check(presentComposeSheet.parameterTypes[index].isAssignableFrom(composeViewModel.declaringClass)) {
            "Library sheet content callback does not match the profiled parameter"
        }
    }
    val actionSort = names.getInt("actionSort")
    val actionFilter = names.getInt("actionFilter")
    val allItems = names.getInt("allItems")
    val favorites = names.getInt("favorites")
    val favoritesLabel = names.getInt("favoritesLabel")
    val settingsLabel = names.getInt("settingsLabel")
    val settingsAction = names.getInt("settingsAction")
    val accountSettingsLabel = names.getInt("accountSettingsLabel")
    val accountSettingsAction = names.getInt("accountSettingsAction")
    val debugSettingsLabel = names.getInt("debugSettingsLabel")
    val debugSettingsAction = names.getInt("debugSettingsAction")
    val debugSettingsEnabled = names.getInt("debugSettingsEnabled")

    val createShareView = members.method("createShareView")
    val createMoreView = members.method("createMoreView")
    val startDialog = members.method("startDialog")
    val dismissDialog = members.method("dismissDialog")
    val dismissDialogAllowingStateLoss = members.method("dismissDialogAllowingStateLoss")
    val isFragmentAdded = members.method("isFragmentAdded")
    val isFragmentStateSaved = members.method("isFragmentStateSaved")
    val fragmentDialog = members.field("fragmentDialog")

    val shareBinding = members.field("shareBinding")
    val shareRecycler = members.field("shareRecycler")
    val epoxyController = members.field("epoxyController")
    val getCurrentData = members.method("getCurrentData")
    val shareCallback = members.field("shareCallback")
    val shareHeaderId = members.field("shareHeaderId")
    val getShareRowCount = members.method("getShareRowCount")
    val getShareRow = members.method("getShareRow")
    val clickShareRow = members.method("clickShareRow")

    val moreViewModel = members.field("moreViewModel")
    val moreCallback = members.field("moreCallback")
    val getActionData = members.method("getActionData")
    val moreSubject = members.field("moreSubject")
    val moreActions = members.field("moreActions")
    val moreShortcuts = members.field("moreShortcuts")
    val buildActionRow = members.method("buildActionRow")
    val clickActionRow = members.method("clickActionRow")
    val actionCallbackSubject = members.field("actionCallbackSubject")

    val toMediaEntity = members.method("toMediaEntity")
    val getLibraryAttributes = members.method("getLibraryAttributes")
    val getPlaylistSortDescriptor = members.method("getPlaylistSortDescriptor")
    val getPlaylistSortOption = members.method("getPlaylistSortOption")
    val getPlaylistSortLabel = members.method("getPlaylistSortLabel")
    val showDialog = members.method("showDialog")
    val getPlaylistSortModel = members.method("getPlaylistSortModel")
    val setPlaylistSortSelection = members.method("setPlaylistSortSelection")
    val dispatchPlaylistSortSelection = members.method("dispatchPlaylistSortSelection")
    val destroyPlaylistSortView = members.method("destroyPlaylistSortView")
    val playlistSortCloseEvent = names.getInt("playlistSortCloseEvent")

    val getCollectionId = members.method("getCollectionId")
    val getCollectionTitle = members.method("getCollectionTitle")
    val getCollectionType = members.method("getCollectionType")
    val isActionEnabled = members.method("isActionEnabled")
    val isActionSelected = members.method("isActionSelected")
}
