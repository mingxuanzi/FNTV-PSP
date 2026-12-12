package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.remote.ServerAddress
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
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

        assertNull(AuthRepositoryImpl.extractFnId("192.0.2.10:5666"))
        assertNull(AuthRepositoryImpl.extractFnId("nas.example.com"))
        assertNull(AuthRepositoryImpl.extractFnId("https://nas.example.com:5667"))
        assertNull(AuthRepositoryImpl.extractFnId("localhost"))
        assertNull(AuthRepositoryImpl.extractFnId("abc"))
        assertFalse(AuthRepositoryImpl.isFnId("192.0.2.10:5666"))
    }

    @Test
    fun ipAndCustomPortOpenNativeLibrary() {
        assertEquals("http://192.0.2.10:8005", ServerAddress.parse("192.0.2.10")?.nativeBase)
        assertEquals("http://192.0.2.10:8005", ServerAddress.parse("http://192.0.2.10")?.nativeBase)
        assertEquals("http://192.0.2.10:5666/v/", ServerAddress.parse("192.0.2.10")?.webUrl)
        assertEquals("https://nas.example.com:8443", ServerAddress.parse("nas.example.com:8443", true)?.nativeBase)
        assertEquals("https://nas.example.com/media", ServerAddress.parse("https://nas.example.com/media")?.nativeBase)
        assertEquals("http://[2001:db8::1]:8005", ServerAddress.parse("2001:db8::1")?.nativeBase)
    }

    @Test
    fun fnIdAndWebPortsNeverRequestNativePassword() {
        listOf("fnid123", "https://5ddd.com/fnid123/").forEach {
            val address = requireNotNull(ServerAddress.parse(it))
            assertNull(address.nativeBase)
            assertEquals("https://5ddd.com/fnid123/v/", address.webUrl)
        }
        assertNull(ServerAddress.parse("192.0.2.10:5666")!!.nativeBase)
        assertEquals("https://nas.example.com:5667/v/", ServerAddress.parse("nas.example.com:5667")?.webUrl)
        assertNull(ServerAddress.parse("https://nas.example.com/v/")!!.nativeBase)
    }

    @Test
    fun explicitWebPortTakesPrecedenceOverNativeFallback() {
        val web = requireNotNull(ServerAddress.parse("http://192.0.2.10:8005/v/"))
        assertNull(web.nativeBase)
        assertEquals("http://192.0.2.10:8005/v/", web.webUrl)
        assertEquals("http://192.0.2.10:5666/v/", ServerAddress.parse("192.0.2.10:8005")?.webUrl)
    }

    @Test
    fun malformedAddressesAreRejected() {
        listOf("", "a b", "https://foo@nas.example.com", "file:///file", "nas.example.com:99999",
            "https://5ddd.com/", "https://nas.example.com?x=1", "nas.example.com:").forEach {
            assertNull(it, ServerAddress.parse(it))
        }
    }
}
