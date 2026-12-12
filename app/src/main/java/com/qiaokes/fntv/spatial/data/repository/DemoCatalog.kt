package com.qiaokes.fntv.spatial.data.repository

import android.content.SharedPreferences
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.Season
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A local library with its own preferences. It has no account, API or network dependencies. */
internal class DemoCatalog(private val preferences: SharedPreferences? = null) : BrowseRepository {
    private val films = DemoLibrary.films
    private val favorites = ConcurrentHashMap.newKeySet<String>()
    private val watched = ConcurrentHashMap.newKeySet<String>()
    private val positions = ConcurrentHashMap<String, Int>()
    private val updatedAt = ConcurrentHashMap<String, Long>()
    private val revisions = MutableStateFlow(0)
    val changes = revisions.asStateFlow()
    val featured: PlayListItem get() = card(films.first())

    init {
        if (preferences != null) {
            for (film in films) {
                val id = film.id
                if (preferences.getBoolean("favorite/$id", false)) favorites.add(id)
                if (preferences.getBoolean("watched/$id", false)) watched.add(id)
                positions[id] = preferences.getInt("progress/$id", 0).coerceIn(0, film.seconds - 1)
                updatedAt[id] = preferences.getLong("updated/$id", 0L)
            }
        }
    }

    private fun collection(guid: String) = when (guid) {
        "demo:all" -> films
        "demo:stereo" -> films.filter { it.format.isStereo }
        "demo:vr" -> films.filter { it.format.isImmersive }
        "demo:favorites" -> films.filter { it.id in favorites }
        else -> emptyList()
    }

    override suspend fun libraries() = listOf(
        MediaLibrary("demo:all", "原创样片", "星际短片", count = films.size),
        MediaLibrary("demo:stereo", "立体影院", "双目 3D", count = collection("demo:stereo").size),
        MediaLibrary("demo:vr", "全景影院", "VR180 / VR360", count = collection("demo:vr").size),
        MediaLibrary("demo:favorites", "我的收藏", "仅保存在本机", count = favorites.size),
    )

    override suspend fun library(
        guid: String,
        page: Int,
        pageSize: Int,
        sortColumn: String,
        sortType: String,
        excludeGroupedVideo: Boolean,
        parentGuid: String,
    ): ItemListPage {
        val library = libraries().firstOrNull { it.guid == guid } ?: return ItemListPage()
        val source = collection(guid)
        val ordered = when (sortColumn) {
            "sort_title" -> {
                val chinese = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
                source.sortedWith { a, b -> chinese.compare(a.title, b.title) }
            }
            else -> source.asReversed()
        }
        val sorted = if (sortType.equals("DESC", true)) ordered.asReversed() else ordered
        val offset = ((page.toLong() - 1) * pageSize).coerceIn(0L, sorted.size.toLong()).toInt()
        return ItemListPage(
            total = sorted.size, mdbName = library.title,
            list = sorted.drop(offset).take(pageSize.coerceAtLeast(0)).map(::item),
        )
    }

    override suspend fun search(query: String): List<MediaItem> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        return films.filter { film ->
            listOf(film.title, "${film.stem}.mp4", film.description, film.format.label, film.format.name, "原创样片")
                .any { it.contains(term, ignoreCase = true) }
        }.sortedByDescending { it.title.startsWith(term, ignoreCase = true) }.map(::item)
    }

    override suspend fun detail(guid: String) = DemoLibrary.byId(guid)?.let(::item)
    override suspend fun seasons(tvGuid: String) = emptyList<Season>()
    override suspend fun episodes(seasonGuid: String) = emptyList<Episode>()

    override suspend fun continueWatching() = films
        .filter { (positions[it.id] ?: 0) > 0 }
        .sortedByDescending { updatedAt[it.id] ?: 0L }
        .map(::card)

    private fun card(film: DemoLibrary.Film): PlayListItem {
        val media = item(film)
        return PlayListItem(
            guid = media.guid, title = media.title, type = media.type, poster = media.poster,
            stillPath = media.stillPath, ancestorName = media.ancestorName, overview = media.overview,
            durationSec = media.durationSec, tsSec = media.watchedTs, watched = media.watched,
        )
    }

    override suspend fun setFavorite(guid: String, favorite: Boolean) = mark(favorites, "favorite", guid, favorite)
    override suspend fun setWatched(guid: String, watched: Boolean) = mark(this.watched, "watched", guid, watched)

    fun recordPosition(guid: String, seconds: Int): Boolean {
        val film = DemoLibrary.byId(guid) ?: return false
        val position = if (seconds >= film.seconds - 1) 0 else seconds.coerceAtLeast(0)
        val now = System.currentTimeMillis()
        positions[guid] = position
        updatedAt[guid] = now
        preferences?.edit()?.putInt("progress/$guid", position)?.putLong("updated/$guid", now)?.apply()
        return true
    }

    private fun mark(set: MutableSet<String>, key: String, guid: String, selected: Boolean): Boolean {
        if (DemoLibrary.byId(guid) == null) return false
        if (selected) set.add(guid) else set.remove(guid)
        preferences?.edit()?.putBoolean("$key/$guid", selected)?.apply()
        revisions.update { it + 1 }
        return true
    }

    private fun item(film: DemoLibrary.Film) = MediaItem(
        guid = film.id, title = film.title, type = MediaType.VIDEO,
        poster = "${film.asset}.jpg", stillPath = "${film.asset}_backdrop.jpg",
        durationSec = film.seconds, ancestorGuid = "demo:all",
        ancestorName = "原创样片 · ${film.format.label}", fileName = "${film.stem}.mp4",
        resolutions = listOf("${film.width} × ${film.height}"), audioTypes = listOf("AAC 2.0"),
        isFavorite = film.id in favorites, watched = film.id in watched, watchedTs = positions[film.id] ?: 0,
        overview = when (film.stem) {
            "dusk_2D" -> "暮光穿过金色星环，远处的卫星慢慢掠过云层。打开「AI 画质」，可以体验实时 2D 转 3D。"
            "orbit_SBS" -> "沿着星环向前飞行，观察近处的卫星和远处的行星。左右眼各有独立画面，适合体验立体景深。"
            "azure_VR180_LR" -> "冰蓝色的行星悬在前方。顺着星环向右望，一颗褐色卫星正从眼前掠过。"
            else -> "金色行星占据了半边天空。转身望向身后，银河正横跨远方的星群。"
        },
    )
}
