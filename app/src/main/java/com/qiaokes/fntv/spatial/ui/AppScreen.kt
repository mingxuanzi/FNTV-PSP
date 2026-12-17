package com.qiaokes.fntv.spatial.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.qiaokes.fntv.spatial.ui.account.AccountRoute
import com.qiaokes.fntv.spatial.ui.detail.DetailRoute
import com.qiaokes.fntv.spatial.ui.home.HomeRoute
import com.qiaokes.fntv.spatial.ui.home.HomeTab
import com.qiaokes.fntv.spatial.ui.library.LibraryRoute

@Composable
internal fun BrowseContent(
    current: AppScreen,
    homeTab: HomeTab,
    homeLibraryGuid: String,
    onTabSelected: (HomeTab) -> Unit,
    onSelectLibrary: (String) -> Unit,
    push: (AppScreen) -> Unit,
    pop: () -> Unit,
    openPlayer: (String, Int, Int) -> Unit,
    onBrowseDemos: (() -> Unit)?,
    onAccountSwitched: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            when (val screen = current) {
                AppScreen.Home -> HomeRoute(
                    selectedTab = homeTab,
                    onTabSelected = onTabSelected,
                    selectedLibraryGuid = homeLibraryGuid,
                    onSelectLibrary = onSelectLibrary,
                    onOpenDetail = { push(AppScreen.Detail(it)) },
                    onOpenDirectory = { guid, title, ancestorGuid ->
                        push(
                            AppScreen.Library(
                                guid = guid,
                                title = title,
                                ancestorGuid = ancestorGuid,
                                isFolder = true,
                            ),
                        )
                    },
                    onPlayContinue = { openPlayer(it.guid, it.tsSec, -1) },
                    onBrowseDemos = onBrowseDemos,
                    onOpenAccount = { push(AppScreen.Account) },
                )
                AppScreen.Account -> AccountRoute(
                    onBack = { pop() },
                    onAccountSwitched = onAccountSwitched,
                )
                is AppScreen.Library -> LibraryRoute(
                    guid = screen.guid,
                    title = screen.title,
                    ancestorGuid = screen.ancestorGuid,
                    isFolder = screen.isFolder,
                    onBack = { pop() },
                    onOpenDetail = { push(AppScreen.Detail(it)) },
                    onOpenLibrary = { guid, title, ancestorGuid ->
                        push(
                            AppScreen.Library(
                                guid = guid,
                                title = title,
                                ancestorGuid = ancestorGuid
                                    .ifBlank { screen.ancestorGuid },
                                isFolder = true,
                            ),
                        )
                    },
                )
                is AppScreen.Detail -> DetailRoute(
                    guid = screen.guid,
                    onBack = { pop() },
                    onOpenDetail = { push(AppScreen.Detail(it)) },
                    onPlay = { guid, sourceIndex -> openPlayer(guid, 0, sourceIndex) },
                )
            }
        }
    }
}
