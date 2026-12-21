package com.qiaokes.fntv.spatial.ui

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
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
import com.qiaokes.fntv.spatial.ui.player.CinemaHandoff
import com.qiaokes.fntv.spatial.ui.player.PLAYER_STAGE_ID
import com.qiaokes.fntv.spatial.ui.player.PlayerPhase
import com.qiaokes.fntv.spatial.ui.player.PlayerWindowScreen
import com.qiaokes.fntv.spatial.ui.player.SPATIAL_DATA_PERMISSION
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import com.qiaokes.fntv.spatial.ui.theme.AppThemeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
    val playerShell by model.playback.collectAsStateWithLifecycle(initialValue = remember(model) {
        val live = model.player.state.value
        AppUiState(live.plan != null, live.shouldUseStage, live.phase, live.error)
    })
    var restoring by remember { mutableStateOf(true) }
    var stageError by remember { mutableStateOf("") }
    var playerRequested by remember { mutableStateOf(model.player.state.value.plan != null) }
    var stageOpen by remember { mutableStateOf(false) }
    var stageWasOpen by remember { mutableStateOf(false) }
    val windowShade = remember { Animatable(0f) }
    val shadeVisible by remember { derivedStateOf { windowShade.value > 0f } }
    var windowCovered by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val navigator = LocalSpatialNavigator.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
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

    LaunchedEffect(account, restoring) {
        val host = activity ?: return@LaunchedEffect
        if (restoring || account == null) return@LaunchedEffect
        // Skip runtime permission dialogs during automated debug play launches.
        if (AppGraph.debugBuild && !debugIntent?.getStringExtra("debug_play_guid").isNullOrBlank()) {
            return@LaunchedEffect
        }
        if (ContextCompat.checkSelfPermission(host, SPATIAL_DATA_PERMISSION) != PackageManager.PERMISSION_GRANTED &&
            !AppGraph.configStore.hasRequestedSpatialDataPermission()
        ) {
            AppGraph.configStore.markSpatialDataPermissionRequested()
            runCatching {
                ActivityCompat.requestPermissions(host, arrayOf(SPATIAL_DATA_PERMISSION), 4102)
            }
        }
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
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE -> isResumed = false
                Lifecycle.Event.ON_DESTROY -> {
                    isResumed = false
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

    if (LocalOnBackPressedDispatcherOwner.current != null) {
        BackHandler(enabled = playerRequested && !stageOpen) { closePlayer() }
    }

    // Loading the plan and dimming the existing window happen together. On
    // return, reveal Home only after the window is actually drawing again.
    // Only the Stage can close itself while the system room window is suspended.
    // Wait for its disposal before handing the same renderer to the window.
    val stageAttached by model.player.stageAttached.collectAsStateWithLifecycle()
    val windowPlayback = playerRequested && !playerShell.shouldUseStage && !stageAttached
    val coverWindow = playerRequested && !windowPlayback
    LaunchedEffect(coverWindow) {
        if (coverWindow) {
            windowShade.animateTo(1f, tween(CinemaHandoff.WINDOW_OUT_MS))
            withFrameNanos { }
            windowCovered = true
        } else {
            windowCovered = false
            if (windowShade.value > 0f) {
                snapshotFlow { isResumed }.first { it }
                withFrameNanos { }
                windowShade.animateTo(0f, tween(CinemaHandoff.WINDOW_IN_MS))
            }
        }
    }

    // Flat films can also play in the system room. VR always requires a Stage.
    // Wait until the host window is RESUMED so PICO OS never rejects openStage
    // during cold-start display wakeup.
    LaunchedEffect(
        playerRequested,
        playerShell.hasPlan,
        playerShell.shouldUseStage,
        stageAttached,
        windowCovered,
        isResumed,
    ) {
        if (!playerRequested) {
            if (stageOpen) {
                stageOpen = false
                // A normal HUD exit closes the Stage before stopping playback.
                if (model.player.state.value.phase != PlayerPhase.IDLE) {
                    runCatching { navigator.closeStage() }
                }
            }
            return@LaunchedEffect
        }
        if (!playerShell.hasPlan || !isResumed) return@LaunchedEffect
        val live = model.player.state.value
        if (live.plan == null) return@LaunchedEffect
        if (!playerShell.shouldUseStage || !live.shouldUseStage) {
            if (!live.shouldUseStage && !model.player.hasStageSurface()) stageOpen = false
            return@LaunchedEffect
        }
        if (!windowCovered || stageOpen) return@LaunchedEffect
        stageOpen = true
        android.util.Log.i("FntvApp", "Opening Full-Space Stage $PLAYER_STAGE_ID")
        runCatching { navigator.openStage(PLAYER_STAGE_ID, StageStyle.Full) }
            .fold(
                onSuccess = { result ->
                    android.util.Log.i("FntvApp", "openStage result=$result")
                    if (result !is OpenStageResult.Allowed) {
                        stageOpen = false
                        closePlayer()
                        stageError = "当前系统状态不允许打开沉浸影院"
                    }
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    android.util.Log.e("FntvApp", "openStage failed", error)
                    stageOpen = false
                    closePlayer()
                    stageError = error.message ?: "无法打开沉浸影院"
                },
            )
    }

    // A host switch keeps the film and the navigation stack. Only Exit returns Home.
    LaunchedEffect(stageOpen) {
        if (stageWasOpen && !stageOpen) {
            if (playerRequested && !model.player.state.value.shouldUseStage &&
                model.player.state.value.plan != null
            ) {
                stageWasOpen = false
                return@LaunchedEffect
            }
            playerRequested = false
            backStack.clear()
            backStack.add(AppScreen.Home)
            runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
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
        stageWasOpen = stageOpen
    }

    // Return to browse window once Stage back action stops the player.
    // Check live controller state too so a paused Lifecycle / stale collectAsStateWithLifecycle
    // snapshot never cancels playerRequested right after openPlayer() is invoked.
    LaunchedEffect(playerRequested, playerShell.phase, playerShell.hasPlan) {
        val live = model.player.state.value
        if (playerRequested &&
            playerShell.phase == PlayerPhase.IDLE &&
            !playerShell.hasPlan &&
            live.phase == PlayerPhase.IDLE &&
            live.plan == null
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
            windowPlayback && !stageOpen -> PlayerWindowScreen(onExit = ::closePlayer)
            playerRequested && windowCovered -> Unit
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
        if (coverWindow || shadeVisible) {
            // Keep the exact current browse frame under the fade. The overlay
            // also intercepts a second tap while the outgoing controls disappear.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    }
                    .drawWithCache {
                        val radius = size.maxDimension * .82f
                        onDrawBehind {
                            val dim = windowShade.value
                            if (dim >= 1f) {
                                drawRect(Color.Black)
                            } else if (dim > 0f) {
                                // The room opens from the centre, with a soft peripheral edge.
                                val open = 1f - dim
                                val edge = (open * 1.36f - .18f).coerceIn(.001f, .999f)
                                drawRect(Brush.radialGradient(
                                    (edge - .18f).coerceAtLeast(0f) to Color.Black.copy(alpha = dim * dim * dim),
                                    (edge + .18f).coerceAtMost(1f) to Color.Black.copy(alpha = 1f - open * open * open),
                                    radius = radius,
                                ))
                            }
                        }
                    },
            ) {
                if (coverWindow && windowCovered && !stageOpen) {
                    StageLaunchOverlay(error = playerShell.error, onCancel = ::closePlayer)
                }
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
private fun StageLaunchOverlay(
    error: String?,
    onCancel: () -> Unit,
) {
    // Skip the spinner on fast opens, and keep Cancel/Back for slow or failed requests.
    var showProgress by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(150L)
        showProgress = true
    }
    if (showProgress || !error.isNullOrBlank()) {
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (error.isNullOrBlank()) {
                CircularProgressIndicator()
                Spacer(Modifier.height(18.dp))
                Text(
                    text = "正在进入沉浸式影院…",
                    color = Color.White,
                    fontSize = 18.sp,
                )
            } else {
                Text(
                    text = error,
                    color = Color(0xFFFF878B),
                    fontSize = 17.sp,
                )
            }
            Spacer(Modifier.height(22.dp))
            Button(
                onClick = onCancel,
                size = ButtonDefaults.Regular,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.surfaceElevated,
                    contentColor = AppColors.textPrimary,
                ),
            ) {
                Text(if (error.isNullOrBlank()) "取消" else "返回", fontSize = 15.sp)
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
