package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FnConnectTest {

    @Test
    fun extractFnIdHandlesBareIdsAndRelayUrls() {
        assertEquals("myfnid123", AuthRepositoryImpl.extractFnId("myfnid123"))
        assertEquals("fn_box-01", AuthRepositoryImpl.extractFnId("  fn_box-01  "))
        assertEquals("myfnid123", AuthRepositoryImpl.extractFnId("https://5ddd.com/myfnid123"))
        assertEquals("myfnid123", AuthRepositoryImpl.extractFnId("http://5ddd.com/myfnid123/v/home"))
        assertEquals("myfnid123", AuthRepositoryImpl.extractFnId("5ddd.com/myfnid123"))
        assertEquals("myfnid123", AuthRepositoryImpl.extractFnId("https://www.5ddd.com/myfnid123/"))

        assertTrue(AuthRepositoryImpl.isFnId("myfnid123"))
        assertTrue(AuthRepositoryImpl.isFnId("https://5ddd.com/myfnid123"))

        assertNull(AuthRepositoryImpl.extractFnId("192.168.1.10:5666"))
        assertNull(AuthRepositoryImpl.extractFnId("nas.example.com"))
        assertNull(AuthRepositoryImpl.extractFnId("https://nas.example.com:5667"))
        assertNull(AuthRepositoryImpl.extractFnId("localhost"))
        assertNull(AuthRepositoryImpl.extractFnId("abc"))
        assertFalse(AuthRepositoryImpl.isFnId("192.168.1.10:5666"))
    }

    @Test
    fun resolveFnConnectBaseUrlPreservesRelayPathAndSwitchesToDirectOrigin() {
        val entry = "https://5ddd.com/myfnid123"
        assertEquals(
            "https://5ddd.com/myfnid123",
            AuthRepositoryImpl.resolveFnConnectBaseUrl("https://5ddd.com/myfnid123/v/home", entry),
        )
        assertEquals(
            "https://my-nas.fnos.net:5667",
            AuthRepositoryImpl.resolveFnConnectBaseUrl("https://my-nas.fnos.net:5667/v/home", entry),
        )
        assertEquals(
            "http://192.168.1.25:5666",
            AuthRepositoryImpl.resolveFnConnectBaseUrl("http://192.168.1.25:5666/v/", entry),
        )
    }

    @Test
    fun applyVerifiedOriginPreservesFnConnectPathSuffix() {
        assertEquals(
            "https://5ddd.com/myfnid123",
            AuthRepositoryImpl.applyVerifiedOriginToFnConnectBaseUrl(
                "https://5ddd.com/myfnid123",
                "https://5ddd.com",
            ),
        )
        assertEquals(
            "https://nas.example.com:8443",
            AuthRepositoryImpl.applyVerifiedOriginToFnConnectBaseUrl(
                "https://nas.example.com:8443",
                "https://nas.example.com:8443",
            ),
        )
    }

    @Test
    fun splitApiBaseAndPathKeepsFnIdPrefixAndExtractsVPath() {
        val relay = FntvHttp.splitApiBaseAndPath("https://5ddd.com/myfnid123/v/api/v1/login".toHttpUrl())
        assertEquals("https://5ddd.com/myfnid123" to "/v/api/v1/login", relay)

        val direct = FntvHttp.splitApiBaseAndPath("https://nas.example.com:5667/v/api/v1/sys/config".toHttpUrl())
        assertEquals("https://nas.example.com:5667" to "/v/api/v1/sys/config", direct)

        val portal = FntvHttp.splitApiBaseAndPath("https://5ddd.com/myfnid123/login".toHttpUrl())
        assertNull(portal)
    }

    @Test
    fun imageHeadersIncludeRelayCookieAndAuthxForFnConnect() {
        val api = FntvApi(
            http = FntvHttp(),
            baseUrl = "https://5ddd.com/myfnid123",
            token = "tok123",
            accessCookie = "gate=ok",
            isFnConnect = true,
        )
        assertEquals(
            "https://5ddd.com/myfnid123/v/api/v1/sys/img/poster.jpg",
            api.imageUrl("/poster.jpg"),
        )
        val headers = api.imageHeaders("/poster.jpg")
        assertEquals("tok123", headers["Authorization"])
        assertTrue(headers["Cookie"].orEmpty().contains("mode=relay"))
        assertTrue(headers["Cookie"].orEmpty().contains("gate=ok"))
        assertTrue(headers["Authx"].orEmpty().contains("sign="))
    }
}
