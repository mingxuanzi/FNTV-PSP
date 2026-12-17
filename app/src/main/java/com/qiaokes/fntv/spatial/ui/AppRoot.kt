package com.qiaokes.fntv.spatial.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.OpenStageResult
import com.pico.spatial.ui.platform.containers.StageStyle
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.platform.FnIdLoginActivity
import com.qiaokes.fntv.spatial.ui.common.AppBackdrop
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.demo.DemoShelf
import com.qiaokes.fntv.spatial.ui.home.HomeTab
import com.qiaokes.fntv.spatial.ui.login.LoginRoute
import com.qiaokes.fntv.spatial.ui.player.PLAYER_STAGE_ID
import com.qiaokes.fntv.spatial.ui.player.PlayerPhase
import com.qiaokes.fntv.spatial.ui.player.PlayerWindowScreen
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import com.qiaokes.fntv.spatial.ui.theme.AppThemeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun AppRoot() {
    val activity = LocalActivity.current
    val debugIntent = activity?.intent
    if (AppGraph.debugBuild && debugIntent?.getBooleanExtra("debug_login_preview", false) == true) {
        AppBackdrop { LoginRoute(preview = true) }
        return
    }
    // The request survives a failed restore, even though no catalog is enabled without an account.
    val demoRequested = remember {
        AppGraph.debugBuild && debugIntent?.getBooleanExtra("debug_demo_library", false) == true
    }
    val model: AppViewModel = viewModel(factory = AppViewModel.Factory)
    val account by model.account.collectAsStateWithLifecycle()
    val playerShell by model.playback.collectAsStateWithLifecycle(initialValue = AppUiState())
    var restoring by remember { mutableStateOf(true) }
    var stageError by remember { mutableStateOf("") }
    var playerRequested by remember { mutableStateOf(false) }
    var stageOpen by remember { mutableStateOf(false) }
    var stageWasOpen by remember { mutableStateOf(false) }
    var stageToWindow by remember { mutableStateOf(false) }
    var resumeOnForeground by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val navigator = LocalSpatialNavigator.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val backStack = remember { mutableStateListOf<AppScreen>(AppScreen.Home) }
    val current = backStack.lastOrNull() ?: AppScreen.Home
    var homeTab by rememberSaveable { mutableStateOf(HomeTab.RECOMMENDED) }
    var homeLibraryGuid by rememberSaveable { mutableStateOf("") }
    var browsingDemos by rememberSaveable { mutableStateOf(false) }

    val systemDark = isSystemInDarkTheme()
    val appearanceMode = AppThemeState.mode
    LaunchedEffect(appearanceMode, systemDark) {
        AppThemeState.applySystemDark(systemDark)
    }

    LaunchedEffect(stageError) {
        if (stageError.isNotBlank()) {
            delay(5000)
            stageError = ""
        }
    }

    LaunchedEffect(Unit) {
        if (demoRequested) AppGraph.enableDemoLibrary()
        model.restoreAccount(debugIntent) { fnId, username, password, accessCode ->
            activity?.let { host ->
                host.startActivity(FnIdLoginActivity.intent(host, fnId, username, password, accessCode))
            }
        }
        restoring = false
    }

    fun resetToHome() {
        backStack.clear()
        backStack.add(AppScreen.Home)
        homeTab = HomeTab.RECOMMENDED
        homeLibraryGuid = ""
        browsingDemos = false
    }

    LaunchedEffect(account) {
        if (account == null) {
            resetToHome()
            playerRequested = false
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    val active = model.player.state.value
                    val usesStage = stageOpen || (active.plan != null && active.shouldUseStage)
                    if (!usesStage) {
                        val wasActive = active.playing || active.autoPlayPending
                        resumeOnForeground = wasActive
                        if (wasActive) {
                            model.player.pause(report = active.playing)
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> if (resumeOnForeground && !stageOpen) {
                    resumeOnForeground = false
                    model.player.resume()
                }
                Lifecycle.Event.ON_DESTROY -> {
                    model.player.stop()
                    scope.launch(Dispatchers.Main.immediate) {
                        runCatching { navigator.closeStage() }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun push(screen: AppScreen) {
        if (backStack.lastOrNull() != screen) backStack.add(screen)
    }

    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    fun closePlayer() {
        playerRequested = false
        model.player.stop()
        if (stageOpen) {
            stageOpen = false
            runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
            scope.launch(Dispatchers.Main.immediate) {
                runCatching { navigator.closeStage() }
            }
        }
    }

    fun openPlayer(
        itemGuid: String,
        startPositionSec: Int? = null,
        autoSubtitleQuery: String? = null,
        sourceIndex: Int = -1,
    ) {
        if (itemGuid.isBlank()) return
        stageError = ""
        playerRequested = true
        model.player.play(
            itemGuid = itemGuid,
            sourceIndex = sourceIndex,
            startPositionSec = startPositionSec,
            autoSubtitleQuery = autoSubtitleQuery,
        )
    }

    // Flat formats play in the Planar window unless Cinema Mode is toggled on.
    // VR180 / VR360 always open the Full-Space Stage; toggling moves the same
    // CypressMediaPlayer between window and Stage while keeping playback position.
    LaunchedEffect(
        playerRequested,
        playerShell.hasPlan,
        playerShell.shouldUseStage,
    ) {
        if (!playerRequested) {
            if (stageOpen) {
                stageOpen = false
                runCatching { navigator.closeStage() }
            }
            return@LaunchedEffect
        }
        if (!playerShell.hasPlan) return@LaunchedEffect
        val useStage = playerShell.shouldUseStage
        if (useStage && !stageOpen) {
            stageOpen = true
            runCatching { navigator.openStage(PLAYER_STAGE_ID, StageStyle.Full) }
                .fold(
                    onSuccess = { result ->
                        if (result !is OpenStageResult.Allowed) {
                            stageOpen = false
                            model.player.setCinemaMode(false)
                            stageError = "当前系统状态不允许打开沉浸影院"
                        }
                    },
                    onFailure = { error ->
                        stageOpen = false
                        model.player.setCinemaMode(false)
                        stageError = error.message ?: "无法打开沉浸影院"
                    },
                )
        } else if (!useStage && stageOpen) {
            stageToWindow = true
            stageOpen = false
            model.player.detachStage()
            runCatching { navigator.closeStage() }
        }
    }

    // Leaving the immersive Stage must always bring the browse window back and
    // land on Home. The window can already be minimized when the Stage opens a
    // second time, so restore it unconditionally instead of tracking ownership.
    LaunchedEffect(stageOpen) {
        if (stageWasOpen && !stageOpen) {
            val returningToWindow = stageToWindow
            if (!returningToWindow) {
                playerRequested = false
                backStack.clear()
                backStack.add(AppScreen.Home)
            }
            stageToWindow = false
            runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
            if (!returningToWindow) {
                delay(150)
                val launchIntent = activity
                    ?.packageManager
                    ?.getLaunchIntentForPackage(activity.packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                    runCatching { activity.startActivity(launchIntent) }
                }
            }
        }
        stageWasOpen = stageOpen
    }

    // Return to browse window once Stage back action stops the player.
    LaunchedEffect(playerRequested, playerShell.phase, playerShell.hasPlan) {
        if (playerRequested &&
            playerShell.phase == PlayerPhase.IDLE &&
            !playerShell.hasPlan
        ) {
            playerRequested = false
        }
    }

    var debugPlayHandled by remember { mutableStateOf(false) }
    LaunchedEffect(account, restoring) {
        if (debugPlayHandled || restoring) return@LaunchedEffect
        model.handleDebugPlayback(debugIntent, account) { guid, start, subtitle ->
            debugPlayHandled = true
            openPlayer(guid, start, subtitle)
        }
    }

    Box(Modifier.fillMaxSize()) {
        when {
            restoring -> SplashScreen()
            account == null -> AppBackdrop { LoginRoute(preview = demoRequested) }
            playerRequested && !stageOpen && !(playerShell.hasPlan && playerShell.shouldUseStage) ->
                PlayerWindowScreen(onExit = ::closePlayer)
            playerRequested -> Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black),
            )
            AppGraph.debugBuild && browsingDemos -> AppBackdrop {
                DemoShelf(
                    onExit = { browsingDemos = false },
                    onPlay = { openPlayer(it, startPositionSec = 0) },
                )
            }
            else -> AppBackdrop {
                BrowseContent(
                    current = current,
                    homeTab = homeTab,
                    homeLibraryGuid = homeLibraryGuid,
                    onTabSelected = { homeTab = it },
                    onSelectLibrary = { homeLibraryGuid = it },
                    push = ::push,
                    pop = ::pop,
                    openPlayer = { guid, start, sourceIndex ->
                        openPlayer(guid, startPositionSec = start, sourceIndex = sourceIndex)
                    },
                    onBrowseDemos = if (AppGraph.debugBuild && !AppGraph.demoLibraryEnabled) ({ browsingDemos = true }) else null,
                    onAccountSwitched = {
                        model.player.stop()
                        resetToHome()
                    },
                )
            }
        }
        if (stageError.isNotBlank()) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AppColors.danger.copy(alpha = 0.92f))
                    .clickable { stageError = "" }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(stageError, color = Color.White, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun SplashScreen() {
    AppBackdrop {
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BrandMark()
            Spacer(Modifier.height(28.dp))
            CircularProgressIndicator()
        }
    }
}
