package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** A process-local catalog for the four bundled debug clips. No account or server data is stored here. */
internal class DemoCatalog {
    private val films = DemoLibrary.films
    private val favorites = ConcurrentHashMap.newKeySet<String>()
    private val watched = ConcurrentHashMap.newKeySet<String>()
    private val positions = ConcurrentHashMap<String, Int>()
    private val collections = linkedMapOf(
        "demo:all" to films,
        "demo:stereo" to films.filter { it.format.isStereo },
        "demo:vr" to films.filter { it.format.isImmersive },
    )
    val libraries = listOf(
        MediaLibrary("demo:all", "原创样片", "星际短片", count = films.size),
        MediaLibrary("demo:stereo", "立体影院", "双目 3D", count = collections.getValue("demo:stereo").size),
        MediaLibrary("demo:vr", "全景影院", "VR180 / VR360", count = collections.getValue("demo:vr").size),
    )

    fun page(guid: String, page: Int, size: Int, column: String, order: String): ItemListPage {
        val source = collections[guid] ?: return ItemListPage()
        val ordered = when (column) {
            "sort_title" -> {
                val chinese = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
                source.sortedWith { a, b -> chinese.compare(a.title, b.title) }
            }
            else -> source.asReversed()
        }
        val sorted = if (order.equals("DESC", true)) ordered.asReversed() else ordered
        val offset = ((page.toLong() - 1) * size).coerceIn(0L, sorted.size.toLong()).toInt()
        return ItemListPage(
            total = sorted.size,
            mdbName = libraries.first { it.guid == guid }.title,
            list = sorted.drop(offset).take(size.coerceAtLeast(0)).map(::item),
        )
    }

    fun search(query: String): List<MediaItem> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        return films.filter { film ->
            listOf(film.title, film.stem, film.description, film.format.label, film.format.name, "原创样片")
                .any { it.contains(term, ignoreCase = true) }
        }.map(::item)
    }

    fun detail(guid: String) = DemoLibrary.byId(guid)?.let(::item)

    fun continueWatching(): List<PlayListItem> = films.map { film ->
        val media = item(film)
        PlayListItem(
            guid = media.guid, title = media.title, type = media.type, poster = media.poster,
            stillPath = media.stillPath, ancestorName = media.ancestorName, overview = media.overview,
            durationSec = media.durationSec, tsSec = media.watchedTs, watched = media.watched,
        )
    }

    fun setFavorite(guid: String, selected: Boolean) = update(favorites, guid, selected)
    fun setWatched(guid: String, selected: Boolean) = update(watched, guid, selected)

    fun recordPosition(guid: String, seconds: Int): Boolean {
        val film = DemoLibrary.byId(guid) ?: return false
        positions[guid] = if (seconds >= film.seconds - 1) 0 else seconds.coerceAtLeast(0)
        return true
    }

    private fun update(set: MutableSet<String>, guid: String, selected: Boolean): Boolean {
        if (DemoLibrary.byId(guid) == null) return false
        if (selected) set.add(guid) else set.remove(guid)
        return true
    }

    private fun item(film: DemoLibrary.Film) = MediaItem(
        guid = film.id,
        title = film.title,
        type = MediaType.VIDEO,
        poster = "${film.asset}.jpg",
        stillPath = "${film.asset}_backdrop.jpg",
        durationSec = film.seconds,
        ancestorGuid = "demo:all",
        ancestorName = "原创样片 · ${film.format.label}",
        fileName = "${film.stem}.mp4",
        resolutions = listOf("${film.width} × ${film.height}"),
        audioTypes = listOf("AAC 2.0"),
        isFavorite = film.id in favorites,
        watched = film.id in watched,
        watchedTs = positions[film.id] ?: 0,
        overview = when (film.stem) {
            "dusk_2D" -> "暮光穿过金色星环，远处的卫星慢慢掠过云层。打开「AI 画质」，可以体验实时 2D 转 3D。"
            "orbit_SBS" -> "沿着星环向前飞行，观察近处的卫星和远处的行星。左右眼各有独立画面，适合体验立体景深。"
            "azure_VR180_LR" -> "冰蓝色的行星悬在前方。顺着星环向右望，一颗褐色卫星正从眼前掠过。"
            else -> "金色行星占据了半边天空。转身望向身后，银河正横跨远方的星群。"
        },
    )
}
