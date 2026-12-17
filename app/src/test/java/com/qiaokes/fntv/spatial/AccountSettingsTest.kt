package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.AppThemeMode
import com.qiaokes.fntv.spatial.domain.model.FnConnectPreference
import com.qiaokes.fntv.spatial.ui.account.AccountViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSettingsTest {
    @Test
    fun accountConnectionLabelsClassifyLanRelayAndPublic() {
        val lan = AccountConfig(account = "mxz", domain = "http://192.168.1.10:5666", token = "t")
        val hostname = AccountConfig(account = "mxz", domain = "http://fnos", token = "t")
        val relay = AccountConfig(account = "mxz", domain = "https://5ddd.com/myfnid123", token = "t")
        val public = AccountConfig(account = "mxz", domain = "https://nas.example.com:5667", token = "t")

        assertEquals("局域网连接", AccountViewModel.connectionTypeLabel(lan))
        assertEquals("局域网连接", AccountViewModel.connectionTypeLabel(hostname))
        assertEquals("中继转发", AccountViewModel.connectionTypeLabel(relay))
        assertEquals("公网连接", AccountViewModel.connectionTypeLabel(public))
        assertEquals("192.168.1.10:5666", AccountViewModel.bareHost(lan.domain))
        assertTrue(AccountViewModel.maskAddress(lan).all { it == '*' })
        assertEquals("myfnid123", AccountViewModel.fnIdForAccount(relay))
    }

    @Test
    fun fnConnectPreferenceReordersReachableRoutes() {
        val candidates = listOf(
            "http://192.168.1.20:5666",
            "https://home.example.com:5667",
            "https://myfnid123.fnos.net",
        )
        assertEquals(
            listOf(
                "http://192.168.1.20:5666",
                "https://home.example.com:5667",
                "https://myfnid123.fnos.net",
            ),
            AuthRepositoryImpl.orderFnConnectCandidates(candidates, FnConnectPreference.AUTO),
        )
        assertEquals(
            listOf(
                "https://home.example.com:5667",
                "http://192.168.1.20:5666",
                "https://myfnid123.fnos.net",
            ),
            AuthRepositoryImpl.orderFnConnectCandidates(candidates, FnConnectPreference.PUBLIC_FIRST),
        )
        assertEquals(
            listOf(
                "https://myfnid123.fnos.net",
                "https://home.example.com:5667",
                "http://192.168.1.20:5666",
            ),
            AuthRepositoryImpl.orderFnConnectCandidates(candidates, FnConnectPreference.RELAY_FIRST),
        )
        assertEquals(0, AuthRepositoryImpl.fnConnectRouteKind("http://10.0.0.5:5666"))
        assertEquals(1, AuthRepositoryImpl.fnConnectRouteKind("https://nas.example.com"))
        assertEquals(2, AuthRepositoryImpl.fnConnectRouteKind("https://abc.fnos.net"))
    }

    @Test
    fun passwordValidationAndStoredEnumsAreBounded() {
        assertEquals("新密码至少需要 6 位", AccountViewModel.validateNewPassword("12345", "12345"))
        assertEquals("两次输入的新密码不一致", AccountViewModel.validateNewPassword("123456", "654321"))
        assertNull(AccountViewModel.validateNewPassword("123456", "123456"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStored("unknown"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStored("dark"))
        assertEquals(FnConnectPreference.AUTO, FnConnectPreference.fromStored(null))
        assertEquals(FnConnectPreference.RELAY_FIRST, FnConnectPreference.fromStored("RELAY_FIRST"))
    }

    @Test
    fun switchRequiresMatchingStoredIdentity() {
        val a = "HTTPS://Nas.Example.com:5667/".let(AccountViewModel::normalizeHost)
        val b = "https://nas.example.com:5667".let(AccountViewModel::normalizeHost)
        assertEquals(a, b)
        assertFalse(a == AccountViewModel.normalizeHost("https://other.example.com"))
    }
}
