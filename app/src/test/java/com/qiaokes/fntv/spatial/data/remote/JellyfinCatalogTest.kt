package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.domain.model.MediaType
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinCatalogTest {
    private val usersRoute = "/Users"

    // Application interceptors always supply a response. No DNS, socket or NAS is involved.
    private fun catalog(
        userId: String = "user1",
        status: Int = 200,
        reply: (Request) -> String = { error("Unexpected request") },
    ): JellyfinCatalog {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Test")
                .body(reply(request).toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return JellyfinCatalog(JellyfinClient(http, "https://example.invalid", userId, "test", "device"))
    }

    @Test
    fun librariesSkipNonVideoCollectionsAndMalformedItems() = runBlocking {
        val libraries = catalog {
            assertEquals("$usersRoute/user1/Views", it.url.encodedPath)
            """{"Items":[null,{"Id":"../bad"},{"Id":"audio","CollectionType":"music"},
                {"Id":"lib_1","Name":"电影","CollectionType":"movies","ChildCount":8}]}"""
        }.getMediaDbList()
        val library = libraries.single()
        assertEquals("电影", library.title)
        assertEquals(8, library.count)
        assertEquals("/Items/lib_1/Images/Primary", library.poster)
    }

    @Test
    fun folderPagesRequestDirectChildrenAndKeepLibraryRoot() = runBlocking {
        val page = catalog {
            assertEquals("$usersRoute/user1/Items", it.url.encodedPath)
            assertEquals("folder", it.url.queryParameter("ParentId"))
            assertEquals("false", it.url.queryParameter("Recursive"))
            assertEquals("60", it.url.queryParameter("StartIndex"))
            assertEquals("30", it.url.queryParameter("Limit"))
            assertEquals("SortName", it.url.queryParameter("SortBy"))
            assertEquals("Ascending", it.url.queryParameter("SortOrder"))
            """{"TotalRecordCount":88,"Items":[{"Type":"Folder","Id":"subfolder"},
                {"Type":"Video","Id":"clip","Name":"片段"}]}"""
        }.getItemList(
            ancestorGuid = "root", page = 3, pageSize = 30, sortColumn = "sort_title",
            sortType = "ASC", parentGuid = "folder", excludeGroupedVideo = false,
        )
        assertEquals(88, page.total)
        assertEquals(MediaType.DIRECTORY, page.list.first().type)
        assertEquals("root", page.list.first().ancestorGuid)
        assertEquals("folder", page.list.last().parentGuid)
    }

    @Test
    fun searchPassesUnencodedTextAndSkipsBlankInput() = runBlocking {
        assertTrue(catalog().search("  ").isEmpty())
        val item = catalog {
            assertEquals("$usersRoute/user1/Items", it.url.encodedPath)
            assertEquals("星空 & 空间/3D?", it.url.queryParameter("SearchTerm"))
            assertEquals("true", it.url.queryParameter("Recursive"))
            """{"Items":[{"Type":"Series","Id":"show","ChildCount":3,"RecursiveItemCount":18}]}"""
        }.search(" 星空 & 空间/3D? ").single()
        assertEquals(MediaType.TV, item.type)
        assertEquals(3, item.localNumberOfSeasons)
        assertEquals(18, item.localNumberOfEpisodes)
    }

    @Test
    fun resumeAndEpisodeCardsKeepSeasonIdentityAndConvertTicks() = runBlocking {
        val catalog = catalog { request ->
            when (request.url.encodedPath) {
                "$usersRoute/user1/Items/Resume" -> assertEquals("Video", request.url.queryParameter("MediaTypes"))
                "$usersRoute/user1/Items" -> {
                    assertEquals("s2", request.url.queryParameter("ParentId"))
                    assertEquals("Episode", request.url.queryParameter("IncludeItemTypes"))
                }
                else -> error("Unexpected route")
            }
            """{"Items":[{"Type":"Episode","Name":"晨昏","Id":"ep","SeriesId":"show","SeriesName":"轨道",
                "SeasonId":"s2","ParentId":"show","ParentIndexNumber":2,"IndexNumber":4,
                "ImageTags":{"Primary":"tag"},"RunTimeTicks":54000000000,
                "UserData":{"Played":false,"PlaybackPositionTicks":36009999999}}]}"""
        }
        val resume = catalog.getPlayList().single()
        assertEquals("s2", resume.parentGuid)
        assertEquals("/Items/show/Images/Primary", resume.poster)
        assertEquals("/Items/ep/Images/Primary", resume.stillPath)
        assertEquals(3600, resume.tsSec)
        assertEquals(5400, resume.durationSec)
        val episode = catalog.getEpisodeList(resume.parentGuid).single()
        assertEquals(resume.stillPath, episode.poster)
        assertEquals(2, episode.seasonNumber)
        assertEquals(4, episode.episodeNumber)
        assertEquals(resume.tsSec, episode.watchedTs)
    }

    @Test
    fun seasonsSortByNumberAndKeepEpisodeCounts() = runBlocking {
        val seasons = catalog {
            assertEquals("/Shows/show/Seasons", it.url.encodedPath)
            assertEquals("user1", it.url.queryParameter("UserId"))
            """{"Items":[{"Type":"Season","Id":"s2","IndexNumber":2,"ChildCount":8},
                {"Type":"Season","Id":"s1","IndexNumber":1,"ChildCount":12}]}"""
        }.getSeasonList("show")
        assertEquals(listOf("s1", "s2"), seasons.map { it.guid })
        assertEquals("show", seasons.first().parentGuid)
        assertEquals(12, seasons.first().localNumberOfEpisodes)
    }

    @Test
    fun movieDetailKeepsFilenameAndLocalArtworkPaths() = runBlocking {
        val movie = requireNotNull(catalog {
            assertEquals("$usersRoute/user1/Items/m1", it.url.encodedPath)
            """{"Id":"m1","Type":"Movie","Overview":null,"ProductionYear":2026,"CommunityRating":8.5,
                "BackdropImageTags":["one"],"UserData":{"Played":true,"IsFavorite":true},
                "MediaSources":[{"Path":"/folder/Orbit_SBS.mp4?discard=1","MediaStreams":[
                {"Type":"Video","Height":1080},{"Type":"Audio","Codec":"aac"}]}]}"""
        }.getItemDetail("m1"))
        assertEquals(MediaType.MOVIE, movie.type)
        assertEquals("Orbit_SBS.mp4", movie.fileName)
        assertEquals("/Items/m1/Images/Backdrop", movie.stillPath)
        assertEquals(listOf("1080p"), movie.resolutions)
        assertEquals(listOf("AAC"), movie.audioTypes)
        assertEquals("", movie.overview)
        assertEquals("2026", movie.releaseDate)
        assertEquals("8.5", movie.voteAverage)
        assertTrue(movie.watched && movie.isFavorite)
    }

    @Test
    fun missingDetailIsDistinctFromNetworkOrAuthorizationFailure() = runBlocking {
        assertNull(catalog(status = 404) { "{}" }.getItemDetail("missing"))
        val failure = runCatching { catalog(status = 403) { "{}" }.getItemDetail("denied") }.exceptionOrNull()
        assertEquals(403, (failure as? JellyfinHttpException)?.code)
    }

    @Test
    fun invalidPathSegmentsAreNeverDispatched() = runBlocking {
        val catalog = catalog()
        for (id in listOf("", "..", "a/b", "a?b", "%2f", "#", "a\\b", "demo:local")) {
            assertTrue(runCatching { catalog.getItemDetail(id) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { catalog.setWatched(id, true) }.exceptionOrNull() is IllegalArgumentException)
        }
        val movie = catalog.parseItem(JSONObject("""{"Id":"valid","Type":"Movie",
            "ParentBackdropItemId":"../bad","ParentPrimaryImageItemId":"https://example.invalid"}"""))
        assertEquals("/Items/valid/Images/Primary", movie.poster)
        assertEquals("", movie.stillPath)
    }

    @Test
    fun favoriteAndWatchedUseUserScopedActionsAndCheckReturnedState() = runBlocking {
        val calls = mutableListOf<String>()
        val catalog = catalog(status = 204) {
            calls += "${it.method} ${it.url.encodedPath}"
            ""
        }
        assertTrue(catalog.setFavorite("movie", true))
        assertTrue(catalog.setFavorite("movie", false))
        assertTrue(catalog.setWatched("movie", true))
        assertTrue(catalog.setWatched("movie", false))
        assertEquals(
            listOf(
                "POST $usersRoute/user1/FavoriteItems/movie",
                "DELETE $usersRoute/user1/FavoriteItems/movie",
                "POST $usersRoute/user1/PlayedItems/movie",
                "DELETE $usersRoute/user1/PlayedItems/movie",
            ),
            calls,
        )
        assertFalse(this@JellyfinCatalogTest.catalog { """{"IsFavorite":false}""" }.setFavorite("movie", true))
    }
}
