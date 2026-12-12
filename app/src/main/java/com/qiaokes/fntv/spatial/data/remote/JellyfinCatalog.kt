package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.Season
import org.json.JSONArray
import org.json.JSONObject

/** Browse the signed-in user's visible videos, preserving the server's folder hierarchy. */
internal class JellyfinCatalog(private val client: JellyfinClient) {
    private val userId get() = checkedId(client.userId)
    private val userPath get() = "Users/$userId"

    suspend fun getMediaDbList(): List<MediaLibrary> =
        client.get("$userPath/Views").items().mapNotNull { view ->
            val category = view.text("CollectionType")
            if (category.lowercase() in NON_VIDEO_LIBRARIES) return@mapNotNull null
            val id = view.id()
            MediaLibrary(
                guid = id,
                title = view.text("Name"),
                category = category,
                poster = image(id, "Primary"),
                count = view.optInt("RecursiveItemCount", view.optInt("ChildCount")).coerceAtLeast(0),
            )
        }

    suspend fun getPlayList(): List<PlayListItem> =
        client.get(
            "$userPath/Items/Resume",
            mapOf("MediaTypes" to "Video", "Limit" to "24", "Fields" to BROWSE_FIELDS),
        ).items().map(::parseItem).filter { it.type in PLAYABLE_TYPES }.map { item ->
            PlayListItem(
                guid = item.guid,
                title = item.title,
                tvTitle = item.tvTitle,
                parentGuid = item.parentGuid,
                type = item.type,
                poster = item.poster,
                stillPath = item.stillPath,
                tsSec = item.watchedTs,
                durationSec = item.durationSec,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
                watched = item.watched,
                watchedTs = item.watchedTs,
                ancestorName = item.ancestorName,
                overview = item.overview,
            )
        }

    suspend fun getItemList(
        ancestorGuid: String,
        page: Int = 1,
        pageSize: Int = 60,
        sortColumn: String = "create_time",
        sortType: String = "DESC",
        tags: JSONObject? = null,
        includeFolders: Boolean = true,
        excludeGroupedVideo: Boolean = true,
        parentGuid: String = "",
    ): ItemListPage {
        val root = checkedId(ancestorGuid)
        val parent = if (parentGuid.isEmpty()) root else checkedId(parentGuid)
        val size = pageSize.coerceAtLeast(1)
        val offset = (page.coerceAtLeast(1) - 1L) * size
        val types = libraryTypes(tags?.optJSONArray("type"), includeFolders)
        if (types.isEmpty()) return ItemListPage()
        // An explicit folder always lists its immediate children. Flatten only for callers
        // that request ungrouped videos or a folder-free view of an entire library.
        val recursive = parentGuid.isEmpty() && (!includeFolders || !excludeGroupedVideo)
        val result = client.get(
            "$userPath/Items",
            mapOf(
                "ParentId" to parent,
                "Recursive" to recursive.toString(),
                "IncludeItemTypes" to types.joinToString(","),
                "Fields" to BROWSE_FIELDS,
                "StartIndex" to offset.toString(),
                "Limit" to size.toString(),
                "SortBy" to when (sortColumn) {
                    "sort_title" -> "SortName"
                    "vote_average" -> "CommunityRating"
                    "release_date" -> "PremiereDate"
                    else -> "DateCreated"
                },
                "SortOrder" to if (sortType.equals("ASC", true)) "Ascending" else "Descending",
            ),
        )
        val items = result.items().map(::parseItem)
            .filter { it.type != MediaType.UNKNOWN && (includeFolders || it.type != MediaType.DIRECTORY) }
            .map { it.copy(ancestorGuid = root, parentGuid = it.parentGuid.ifEmpty { parent }) }
        return ItemListPage(
            total = result.optInt("TotalRecordCount", items.size).coerceAtLeast(items.size),
            list = items,
        )
    }

    suspend fun getItemDetail(guid: String): MediaItem? {
        val result = try {
            client.get("$userPath/Items/${checkedId(guid)}")
        } catch (error: JellyfinHttpException) {
            if (error.code == 404) return null
            throw error
        }
        return result.takeIf { it.id().equals(guid, ignoreCase = true) }?.let(::parseItem)
    }

    suspend fun getSeasonList(tvGuid: String): List<Season> =
        client.get(
            "/Shows/${checkedId(tvGuid)}/Seasons",
            mapOf("UserId" to userId, "IsMissing" to "false", "Fields" to BROWSE_FIELDS),
        ).items().map(::parseItem).filter { it.type == MediaType.SEASON }.map { item ->
            Season(
                guid = item.guid,
                title = item.title,
                parentGuid = tvGuid,
                seasonNumber = item.seasonNumber,
                localNumberOfEpisodes = item.localNumberOfEpisodes,
                poster = item.poster,
            )
        }.sortedBy { it.seasonNumber }

    // A resume entry can open a season directly, without a prior /Shows request or series ID.
    suspend fun getEpisodeList(seasonGuid: String): List<Episode> =
        client.get(
            "$userPath/Items",
            mapOf(
                "ParentId" to checkedId(seasonGuid),
                "IncludeItemTypes" to "Episode",
                "Recursive" to "false",
                "IsMissing" to "false",
                "SortBy" to "IndexNumber",
                "SortOrder" to "Ascending",
                "Fields" to BROWSE_FIELDS,
            ),
        ).items().map(::parseItem).filter { it.type == MediaType.EPISODE }.map { item ->
            Episode(
                guid = item.guid,
                title = item.title,
                tvTitle = item.tvTitle,
                parentGuid = seasonGuid,
                parentTitle = item.parentTitle,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
                poster = item.stillPath.ifEmpty { item.poster },
                durationSec = item.durationSec,
                watchedTs = item.watchedTs,
                watched = item.watched,
                overview = item.overview,
            )
        }.sortedBy { it.episodeNumber }

    suspend fun search(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        return client.get(
            "$userPath/Items",
            mapOf(
                "SearchTerm" to query.trim(),
                "Recursive" to "true",
                "IncludeItemTypes" to "Movie,Series,Episode,Video,MusicVideo",
                "Fields" to BROWSE_FIELDS,
            ),
        ).items().map(::parseItem).filter { it.type in PLAYABLE_TYPES || it.type == MediaType.TV }
    }

    suspend fun setFavorite(guid: String, favorite: Boolean): Boolean =
        updateUserData("FavoriteItems", guid, "IsFavorite", favorite)

    suspend fun setWatched(guid: String, watched: Boolean): Boolean =
        updateUserData("PlayedItems", guid, "Played", watched)

    private suspend fun updateUserData(route: String, guid: String, field: String, value: Boolean): Boolean {
        val path = "$userPath/$route/${checkedId(guid)}"
        val result = if (value) client.post(path) else client.delete(path)
        return result.isNull(field) || result.optBoolean(field) == value
    }

    internal fun parseItem(json: JSONObject): MediaItem {
        val id = checkedId(json.id())
        val type = json.mediaType()
        val episode = type == MediaType.EPISODE
        val season = type == MediaType.SEASON
        val series = type == MediaType.TV
        val seriesId = json.id("SeriesId")
        val parent = when {
            episode -> json.id("SeasonId")
            season -> seriesId
            else -> ""
        }.ifEmpty { json.id("ParentId") }
        val data = json.optJSONObject("UserData")
        val source = json.optJSONArray("MediaSources")?.optJSONObject(0)
        val duration = seconds(json.optLong("RunTimeTicks", source?.optLong("RunTimeTicks") ?: 0))
        val progress = seconds(data?.optLong("PlaybackPositionTicks") ?: 0)
        val index = json.optInt("IndexNumber")
        val children = json.optInt("ChildCount").coerceAtLeast(0)
        val episodes = when {
            season -> children
            series -> json.optInt("RecursiveItemCount").coerceAtLeast(0)
            else -> 0
        }
        val streams = (json.optJSONArray("MediaStreams") ?: source?.optJSONArray("MediaStreams")).objects()
        val primary = image(id, "Primary")
        val imageTags = json.optJSONObject("ImageTags")
        val parentImageId = json.id("ParentPrimaryImageItemId")
        val parentBackdropId = json.id("ParentBackdropItemId")
        val poster = when {
            episode && seriesId.isNotEmpty() -> image(seriesId, "Primary")
            parentImageId.isNotEmpty() && imageTags?.has("Primary") != true -> image(parentImageId, "Primary")
            else -> primary
        }
        val still = when {
            episode && imageTags?.has("Primary") == true -> primary
            (json.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0 -> image(id, "Backdrop")
            imageTags?.has("Thumb") == true -> image(id, "Thumb")
            parentBackdropId.isNotEmpty() -> image(parentBackdropId, "Backdrop")
            episode -> primary
            else -> ""
        }
        val canPlay = !json.text("PlayAccess").equals("None", true) &&
            !json.text("LocationType").equals("Virtual", true) && !json.optBoolean("IsMissing")
        return MediaItem(
            guid = id,
            title = json.text("Name"),
            type = type,
            tvTitle = json.text("SeriesName"),
            parentGuid = parent,
            parentTitle = if (episode) json.text("SeasonName") else json.text("SeriesName"),
            poster = poster,
            stillPath = still,
            overview = json.text("Overview"),
            voteAverage = json.text("CommunityRating"),
            releaseDate = json.text("PremiereDate").take(10).ifEmpty { json.text("ProductionYear") },
            isFavorite = data?.optBoolean("IsFavorite") == true,
            watched = data?.optBoolean("Played") == true,
            watchedTs = if (duration > 0) progress.coerceAtMost(duration) else progress,
            durationSec = duration,
            seasonNumber = if (season) index else json.optInt("ParentIndexNumber"),
            episodeNumber = if (episode) index else 0,
            numberOfSeasons = if (series) children else 0,
            localNumberOfSeasons = if (series) children else 0,
            numberOfEpisodes = episodes,
            localNumberOfEpisodes = episodes,
            fileName = json.text("Path").ifEmpty { source?.text("Path").orEmpty() }
                .substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('\\'),
            canPlay = canPlay,
            playError = if (canPlay) "" else "此视频当前不可播放",
            resolutions = streams.filter { it.text("Type").equals("Video", true) }
                .map { it.optInt("Height") }.filter { it > 0 }.map { "${it}p" }.distinct(),
            audioTypes = streams.filter { it.text("Type").equals("Audio", true) }
                .map { it.text("Codec").uppercase() }.filter { it.isNotEmpty() }.distinct(),
        )
    }
}

private val ITEM_ID = Regex("[A-Za-z0-9_-]{1,128}")
private val NON_VIDEO_LIBRARIES = setOf("music", "books", "photos", "livetv", "audiobooks")
private val PLAYABLE_TYPES = setOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.VIDEO)
private const val BROWSE_FIELDS = "Overview,ParentId,ChildCount,RecursiveItemCount"

private fun checkedId(value: String) = value.also { require(ITEM_ID.matches(it)) { "无效的媒体标识" } }

private fun image(id: String, type: String) = "/Items/${checkedId(id)}/Images/$type"

private fun seconds(ticks: Long) = (ticks / 10_000_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key).trim()

private fun JSONObject.id(key: String = "Id") = text(key).takeIf(ITEM_ID::matches).orEmpty()

private fun JSONObject.items() = optJSONArray("Items").objects().filter { it.id().isNotEmpty() }

private fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }
}

private fun JSONObject.mediaType(): MediaType = when (text("Type").lowercase()) {
    "movie" -> MediaType.MOVIE
    "series" -> MediaType.TV
    "season" -> MediaType.SEASON
    "episode" -> MediaType.EPISODE
    "video", "musicvideo", "trailer" -> MediaType.VIDEO
    "folder", "boxset", "collectionfolder", "playlist", "userview" -> MediaType.DIRECTORY
    else -> when {
        optBoolean("IsFolder") -> MediaType.DIRECTORY
        text("MediaType").equals("Video", true) -> MediaType.VIDEO
        else -> MediaType.UNKNOWN
    }
}

private fun libraryTypes(tags: JSONArray?, includeFolders: Boolean): List<String> {
    val wanted = if (tags == null) {
        setOf("Movie", "TV", "Video", "Directory")
    } else {
        (0 until tags.length()).map { tags.optString(it) }.toSet()
    }
    return buildList {
        if ("Movie" in wanted) add("Movie")
        if ("TV" in wanted || "Series" in wanted) add("Series")
        if ("Video" in wanted) {
            add("Video")
            add("MusicVideo")
        }
        if ("Season" in wanted) add("Season")
        if ("Episode" in wanted) add("Episode")
        if (includeFolders && ("Directory" in wanted || "Folder" in wanted)) {
            add("Folder")
            add("BoxSet")
        }
    }
}
