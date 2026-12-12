package com.qiaokes.fntv.spatial.data.remote

import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JellyfinClientTest {
    private val base = "https://media.example.invalid/nas"
    private fun mock(reply: (Request) -> Pair<Int, String>) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val (code, body) = reply(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("test").body(body.toResponseBody()).build()
        }.build()

    @Test fun passwordGoesOnlyToSelectedServerOnce() = runBlocking {
        val secret = UUID.randomUUID().toString()
        val session = UUID.randomUUID().toString()
        var requests = 0
        val http = mock { request ->
            assertFalse(request.url.toString().contains(secret))
            assertFalse(request.url.toString().contains(session))
            assertEquals("media.example.invalid", request.url.host)
            val header = requireNotNull(request.header("Authorization"))
            assertTrue(header.contains("FNTV Spatial"))
            if (requests++ == 0) {
                assertEquals("/nas/Users/AuthenticateByName", request.url.encodedPath)
                assertEquals("POST", request.method)
                assertFalse(header.contains("Token="))
                val body = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                assertEquals("viewer", body.getString("Username"))
                assertEquals(secret, body.getString("Pw"))
                200 to JSONObject().put("User", JSONObject().put("Name", "Viewer").put("Id", "u1"))
                    .put("AccessToken", session).toString()
            } else {
                assertTrue(header.contains(session))
                assertFalse(header.contains(secret))
                assertEquals("/nas/Users/u1/Views", request.url.encodedPath)
                200 to """[{"Id":"album"}]"""
            }
        }
        val account = JellyfinClient.authenticate(http, base, "viewer", secret, "unit-test")
        assertTrue(account.useHttps)
        assertEquals("Viewer", account.displayName)
        val api = JellyfinClient(http, account.domain, account.userId, account.token, account.deviceId)
        assertEquals(1, api.get("Users/u1/Views").getJSONArray("Items").length())
        assertEquals(2, requests)
    }

    @Test fun errorsAndRedirectsNeverBecomeSessions() = runBlocking {
        for (status in listOf(301, 307, 401, 403, 500)) {
            var count = 0
            val http = mock { count++; status to "unused" }
            val error = runCatching {
                JellyfinClient.authenticate(http, base, "viewer", UUID.randomUUID().toString(), "unit-test")
            }.exceptionOrNull()
            assertEquals(status, (error as JellyfinHttpException).code)
            assertEquals(1, count)
        }
    }

    @Test fun rejectForeignImagesAndStreamingOrigins() = runBlocking {
        val api = JellyfinClient(mock { error("unexpected request") }, base, "u1", "", "device")
        assertNull(api.imageUrl("/Items/../Images/Primary"))
        assertNull(api.imageUrl("https://media.example.invalid/Items/id/Images/Primary"))
        assertEquals("$base/Items/id/Images/Thumb", api.imageUrl("/Items/id/Images/Thumb"))
        for (other in listOf("http://media.example.invalid", "https://other.example.invalid", base.replace("/nas", ":8443"))) {
            assertTrue(runCatching { api.playlist(other) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
