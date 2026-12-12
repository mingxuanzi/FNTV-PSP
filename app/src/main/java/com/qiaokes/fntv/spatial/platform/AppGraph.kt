package com.qiaokes.fntv.spatial.platform

import android.content.Context
import android.content.pm.ApplicationInfo
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.remote.LocalPlaybackProxy
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.BrowseRepository
import com.qiaokes.fntv.spatial.data.repository.DemoCatalog
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.data.repository.MediaRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.PosterLoader
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.ui.player.PlayerController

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

    lateinit var configStore: ConfigStore
        private set
    lateinit var http: FntvHttp
        private set
    lateinit var authRepository: AuthRepositoryImpl
        private set
    lateinit var mediaRepository: MediaRepositoryImpl
        private set
    private lateinit var samples: Lazy<DemoCatalog>
    private lateinit var samplePosters: Lazy<PosterLoader>
    internal val browseRepository: BrowseRepository
        get() = if (currentAccount() == null) samples.value else mediaRepository
    lateinit var playbackProxy: LocalPlaybackProxy
        private set
    lateinit var playerController: PlayerController
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            configStore = ConfigStore(context)
            http = FntvHttp()
            authRepository = AuthRepositoryImpl(configStore, http, PosterDiskCache(context.cacheDir.resolve("posters")))
            debugBuild = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val assets = context.applicationContext.assets
            val app = context.applicationContext
            samples = lazy { DemoCatalog(app.getSharedPreferences("original-samples", Context.MODE_PRIVATE)) }
            samplePosters = lazy {
                val allowed = DemoLibrary.films.flatMap { listOf("${it.asset}.jpg", "${it.asset}_backdrop.jpg") }.toSet()
                PosterLoader(PosterDiskCache(app.cacheDir.resolve("demo-posters")), "original-samples-v1") { path ->
                    if (path in allowed) assets.open(path).use { it.readBytes() } else null
                }
            }
            mediaRepository = MediaRepositoryImpl(authRepository, debugBuild) { path ->
                assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            playbackProxy = LocalPlaybackProxy(http)
            playerController = PlayerController(context.applicationContext, mediaRepository, configStore, playbackProxy)
            initialized = true
        }
    }

    fun isInitialized(): Boolean = initialized

    internal val posters: PosterLoader?
        get() = when {
            !initialized -> null
            currentAccount() == null -> samplePosters.value
            else -> authRepository.posters
        }

    fun currentAccount(): AccountConfig? = if (initialized) authRepository.currentAccount() else null
}
