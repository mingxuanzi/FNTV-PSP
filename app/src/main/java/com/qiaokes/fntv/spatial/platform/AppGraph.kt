package com.qiaokes.fntv.spatial.platform

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Environment
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.download.FntvOfflineDownloadResolver
import com.qiaokes.fntv.spatial.data.download.OfflineDownloadManager
import com.qiaokes.fntv.spatial.data.local.AppCacheStore
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.remote.LocalPlaybackProxy
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.data.repository.MediaRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.PosterLoader
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.AppThemeMode
import com.qiaokes.fntv.spatial.ui.player.PlayerController
import com.qiaokes.fntv.spatial.ui.theme.AppThemeState

/**
 * Process-wide service graph. Spatial container compositions are separate
 * Compose trees, so the account, repository and player are intentionally
 * shared here instead of being scoped to a single WindowContainer.
 */
object AppGraph {
    @Volatile
    private var initialized = false

    @Volatile
    var debugBuild: Boolean = false
        private set

    @Volatile private var demoRequested = false
    private lateinit var demoPosters: Lazy<PosterLoader>
    val demoLibraryEnabled: Boolean
        get() = debugBuild && demoRequested && currentAccount() != null

    /** Invoked only from an explicit debug launch. A normal app process always starts in NAS mode. */
    fun enableDemoLibrary() {
        if (debugBuild) demoRequested = true
    }

    lateinit var appContext: android.content.Context
        private set
    lateinit var configStore: ConfigStore
        private set
    lateinit var appCacheStore: AppCacheStore
        private set
    lateinit var http: FntvHttp
        private set
    lateinit var authRepository: AuthRepositoryImpl
        private set
    lateinit var mediaRepository: MediaRepositoryImpl
        private set
    lateinit var playbackCacheManager: PlaybackCacheManager
        private set
    lateinit var playbackProxy: LocalPlaybackProxy
        private set
    lateinit var offlineDownloads: OfflineDownloadManager
        private set
    lateinit var playerController: PlayerController
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val applicationContext = context.applicationContext
            appContext = applicationContext
            configStore = ConfigStore(applicationContext)
            appCacheStore = AppCacheStore(applicationContext)
            AppThemeState.setMode(AppThemeMode.fromStored(configStore.getAppearanceMode()))
            http = FntvHttp()
            authRepository = AuthRepositoryImpl(configStore, http, PosterDiskCache(context.cacheDir.resolve("posters")))
            debugBuild = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val assets = context.applicationContext.assets
            val cacheDir = context.cacheDir
            demoPosters = lazy {
                val allowed = DemoLibrary.films.flatMap { listOf("${it.asset}.jpg", "${it.asset}_backdrop.jpg") }.toSet()
                PosterLoader(PosterDiskCache(cacheDir.resolve("demo-posters")), "original-samples-v1") { path ->
                    if (path in allowed) assets.open(path).use { it.readBytes() } else null
                }
            }
            mediaRepository = MediaRepositoryImpl(authRepository, debugBuild, { demoLibraryEnabled }) { path ->
                assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            playbackCacheManager = PlaybackCacheManager(
                configStore = configStore,
                rootDir = cacheDir.resolve("playback_cache"),
            )
            playbackProxy = LocalPlaybackProxy(http, playbackCacheManager)
            val offlineRoot = (applicationContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: applicationContext.filesDir)
                .resolve("FeiNiuDownloads")
            offlineRoot.mkdirs()
            offlineDownloads = OfflineDownloadManager(
                rootDir = offlineRoot,
                resolver = FntvOfflineDownloadResolver(authRepository),
                clientProvider = { http.client(trustAll = true) },
                ownerKeyProvider = {
                    authRepository.currentAccount()?.let { account ->
                        "${account.domain.trimEnd('/').lowercase()}|${account.account.lowercase()}"
                    }.orEmpty()
                },
            )
            playerController = PlayerController(
                context.applicationContext,
                mediaRepository,
                configStore,
                playbackProxy,
                playbackCacheManager,
            )
            initialized = true
        }
    }

    fun isInitialized(): Boolean = initialized

    internal val posters: PosterLoader?
        get() = when {
            !initialized -> null
            demoLibraryEnabled -> demoPosters.value
            else -> authRepository.posters
        }

    fun currentAccount(): AccountConfig? = if (initialized) authRepository.currentAccount() else null
}
