package com.qiaokes.fntv.spatial.platform

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLEncoder

/**
 * FN Connect OAuth helper (`https://5ddd.com/<fnId>`).
 *
 * Follows the same single-pass OAuth flow as `fntv-electron`:
 * 1. Clears stale session cookies before opening `https://5ddd.com/<fnId>` with `mode=relay`.
 * 2. Auto-fills access code (if required) and username/password (if supplied) ONCE on `/login`.
 * 3. NEVER fetches `/v/api/v1/sys/config` while still on `/login` (prevents double-login redirect!).
 * 4. Once signed in, prefers an already-valid `Trim-MC-token` session cookie first; otherwise
 *    follows the `nas_oauth` `/signin` consent flow, auto-approves once, exchanges `code` via
 *    `/v/api/v1/auth`, verifies any access-code gateway session, and adopts the account.
 */
class FnIdLoginActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var completing = false
    private var exchanging = false
    private var cookieChecking = false
    private var sysConfigHandled = false
    private var fnConnectUrl = ""
    private var baseUrl = ""
    private var capturedCookieHeader = ""
    private lateinit var fnId: String
    private lateinit var username: String
    private lateinit var password: String
    private var accessCode: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rawFnId = intent.getStringExtra(EXTRA_FN_ID).orEmpty().trim()
        fnId = AuthRepositoryImpl.extractFnId(rawFnId).orEmpty()
        username = intent.getStringExtra(EXTRA_USERNAME).orEmpty().trim()
        password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        accessCode = intent.getStringExtra(EXTRA_ACCESS_CODE).orEmpty().trim()
        if (fnId.isBlank()) {
            finish()
            return
        }
        fnConnectUrl = "https://5ddd.com/$fnId"
        baseUrl = fnConnectUrl

        window.statusBarColor = Color.rgb(7, 11, 18)
        window.navigationBarColor = Color.rgb(7, 11, 18)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(7, 11, 18))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(18, 10, 18, 10)
            setBackgroundColor(Color.rgb(17, 24, 35))
        }
        val back = TextView(this).apply {
            text = "‹"
            setTextColor(Color.WHITE)
            textSize = 30f
            setPadding(8, 0, 20, 0)
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "FN Connect 登录 · $fnId"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        bar.addView(back)
        bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 5
            progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(51, 112, 255))
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        webView = WebView(this)
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadsImagesAutomatically = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.setSupportMultipleWindows(true)
        settings.userAgentString = FntvHttp.USER_AGENT
        webView.addJavascriptInterface(Bridge(), "FntvWebBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                progress.progress = 15
                if (!url.isNullOrBlank() && url != "about:blank") {
                    updateBaseUrl(url)
                    tryExtractOAuthResultCode(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progress.progress = 100
                if (!url.isNullOrBlank() && url != "about:blank") {
                    updateBaseUrl(url)
                    tryExtractOAuthResultCode(url)
                }
                runCatching { view?.evaluateJavascript(injectionScript(), null) }
                // Give cookies a moment to commit, then check if a valid Trim-MC-token is already ready.
                scope.launch {
                    delay(350)
                    tryCompleteFromSession()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()
                if (!url.isNullOrBlank()) {
                    updateBaseUrl(url)
                    if (tryExtractOAuthResultCode(url)) {
                        return true
                    }
                }
                return false
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                if (isFinishing || isDestroyed) {
                    handler?.cancel()
                    return
                }
                AlertDialog.Builder(this@FnIdLoginActivity)
                    .setTitle("证书不受信任")
                    .setMessage("当前 FN Connect / NAS 服务器使用了自签名证书。仅在信任该服务器时继续。")
                    .setPositiveButton("继续") { _, _ -> handler?.proceed() }
                    .setNegativeButton("取消") { _, _ -> handler?.cancel() }
                    .show()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = webView
                resultMsg.sendToTarget()
                return true
            }
        }
        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        status = TextView(this).apply {
            text = "正在连接 FN Connect 安全通道（$fnId）…"
            setTextColor(Color.rgb(154, 168, 186))
            textSize = 12f
            setPadding(18, 8, 18, 12)
            setBackgroundColor(Color.rgb(10, 15, 24))
        }
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        // Start from a clean cookie jar (mirrors fntv-electron's isolated per-login partition)
        // so stale Trim-MC-token cookies never trigger premature completion or double-login loops.
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        cookieManager.removeAllCookies {
            if (isFinishing || isDestroyed) return@removeAllCookies
            cookieManager.setCookie(fnConnectUrl, "mode=relay; path=/; secure")
            cookieManager.setCookie("https://5ddd.com", "mode=relay; path=/; secure")
            cookieManager.flush()
            webView.loadUrl(fnConnectUrl)
            startCookiePolling()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateBaseUrl(url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        baseUrl = AuthRepositoryImpl.resolveFnConnectBaseUrl(url, fnConnectUrl)
    }

    private fun tryExtractOAuthResultCode(url: String): Boolean {
        if (completing || exchanging) return false
        if (!url.contains("/v/oauth/result")) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val code = uri.getQueryParameter("code")?.trim().orEmpty()
        if (code.isBlank()) return false
        exchangeAuthCode(code)
        return true
    }

    private fun startCookiePolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            repeat(240) {
                delay(1000)
                if (completing || exchanging) return@launch
                tryCompleteFromSession()
            }
        }
    }

    private suspend fun tryCompleteFromSession() {
        if (completing || exchanging || cookieChecking || isFinishing || isDestroyed) return
        val currentUrl = runCatching { webView.url }.getOrNull().orEmpty()
        if (currentUrl.isBlank() || currentUrl == "about:blank") return
        // Do not inspect stale/partial cookies while still sitting on the login form.
        if (currentUrl.contains("/login", ignoreCase = true)) return

        cookieChecking = true
        try {
            val resolvedBase = AuthRepositoryImpl.resolveFnConnectBaseUrl(currentUrl, fnConnectUrl)
            val candidates = listOf(
                resolvedBase,
                baseUrl,
                fnConnectUrl,
                "https://5ddd.com",
            ).filter { it.isNotBlank() }.distinct()
            var token: String? = null
            for (candidate in candidates) {
                val cookie = CookieManager.getInstance().getCookie(candidate) ?: continue
                val found = cookie.split(';')
                    .map { it.trim() }
                    .firstOrNull { it.startsWith("Trim-MC-token=") }
                    ?.substringAfter('=')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                if (found != null) {
                    token = found
                    break
                }
            }
            if (token == null) return

            val session = establishTargetSession(resolvedBase) ?: return
            val api = FntvApi(
                http = AppGraph.http,
                baseUrl = session.baseUrl,
                token = token,
                accessCookie = session.accessCookie,
                isFnConnect = AuthRepositoryImpl.isFnConnectHost(session.baseUrl),
                trustAll = true,
            )
            val verification = runCatching { api.getUserInfo() }.getOrNull()
            if (verification == null || !verification.success) {
                Log.d(TAG, "Trim-MC-token cookie not accepted yet on ${session.baseUrl}; continuing OAuth flow")
                return
            }
            baseUrl = session.baseUrl
            status.text = "已检测到有效登录态，正在进入飞牛影视…"
            completeWithToken(token, session.baseUrl, session.accessCookie, verification.obj())
        } finally {
            cookieChecking = false
        }
    }

    private data class VerifiedTargetSession(
        val baseUrl: String,
        val accessCookie: String,
    )

    /**
     * Establishes any access-code gateway session required by [targetBaseUrl] and
     * collects non-token WebView gateway cookies so subsequent native API, poster,
     * and playback requests work seamlessly.
     */
    private suspend fun establishTargetSession(targetBaseUrl: String): VerifiedTargetSession? {
        var effectiveBase = targetBaseUrl.trimEnd('/')
        val extraCookies = mutableListOf<String>()

        if (accessCode.isNotBlank()) {
            val outcome = AppGraph.http.verifyAccessCode(effectiveBase, accessCode, trustAll = true)
            if (!outcome.success) {
                status.text = outcome.error ?: "访问码验证失败，请返回核对后重试"
                return null
            }
            effectiveBase = AuthRepositoryImpl.applyVerifiedOriginToFnConnectBaseUrl(effectiveBase, outcome.baseUrl)
            if (outcome.cookie.isNotBlank()) extraCookies += outcome.cookie
        }

        val webCookies = listOf(effectiveBase, fnConnectUrl, "https://5ddd.com")
            .distinct()
            .mapNotNull { CookieManager.getInstance().getCookie(it) }
        webCookies.forEach { raw ->
            val filtered = filterGatewayCookies(raw)
            if (filtered.isNotBlank()) extraCookies += filtered
        }
        if (capturedCookieHeader.isNotBlank()) {
            val filtered = filterGatewayCookies(capturedCookieHeader)
            if (filtered.isNotBlank()) extraCookies += filtered
        }
        return VerifiedTargetSession(
            baseUrl = effectiveBase,
            accessCookie = mergeCookiePairs(extraCookies),
        )
    }

    private fun exchangeAuthCode(code: String) {
        if (completing || exchanging) return
        exchanging = true
        status.text = "已获取 OAuth 授权码，正在换取媒体令牌…"
        scope.launch {
            try {
                val targetBase = baseUrl.ifBlank { fnConnectUrl }
                val session = establishTargetSession(targetBase)
                if (session == null) {
                    exchanging = false
                    return@launch
                }
                baseUrl = session.baseUrl
                val api = FntvApi(
                    http = AppGraph.http,
                    baseUrl = session.baseUrl,
                    accessCookie = session.accessCookie,
                    isFnConnect = AuthRepositoryImpl.isFnConnectHost(session.baseUrl),
                    trustAll = true,
                )
                val token = api.auth(code)
                exchanging = false
                if (token.isNullOrBlank()) {
                    status.text = "OAuth 授权码换取令牌失败，请重试。"
                } else {
                    completeWithToken(token, session.baseUrl, session.accessCookie)
                }
            } catch (error: Throwable) {
                exchanging = false
                status.text = "换取令牌失败：${error.message ?: "网络错误"}"
            }
        }
    }

    private fun completeWithToken(
        token: String,
        targetBase: String = baseUrl,
        accessCookie: String = "",
        preloadedUserInfo: JSONObject? = null,
    ) {
        if (completing) return
        completing = true
        scope.launch {
            try {
                val finalSession = if (accessCookie.isBlank() && accessCode.isNotBlank()) {
                    establishTargetSession(targetBase) ?: run {
                        completing = false
                        return@launch
                    }
                } else {
                    VerifiedTargetSession(targetBase.trimEnd('/'), accessCookie)
                }
                val resolvedBase = finalSession.baseUrl
                val api = FntvApi(
                    http = AppGraph.http,
                    baseUrl = resolvedBase,
                    token = token,
                    accessCookie = finalSession.accessCookie,
                    isFnConnect = AuthRepositoryImpl.isFnConnectHost(resolvedBase),
                    trustAll = true,
                )
                val infoData = preloadedUserInfo ?: run {
                    val info = api.getUserInfo()
                    if (!info.success) {
                        completing = false
                        status.text = "授权已返回，但 NAS 未接受该登录态；请重试。"
                        return@launch
                    }
                    info.obj()
                }
                val resolvedName = infoData?.optString("username").orEmpty()
                    .ifBlank { infoData?.optString("nickname").orEmpty() }
                    .ifBlank { username }
                    .ifBlank { "FN ID 用户" }
                val sys = runCatching { api.getSysConfig() }.getOrNull()
                val serverName = sys?.optString("server_name").orEmpty()
                val account = AccountConfig(
                    account = resolvedName,
                    domain = resolvedBase,
                    token = token,
                    accessCode = accessCode,
                    accessCookie = finalSession.accessCookie,
                    useHttps = resolvedBase.startsWith("https://"),
                    isFnConnect = AuthRepositoryImpl.isFnConnectHost(resolvedBase),
                    displayName = resolvedName,
                    serverName = serverName,
                    isAdmin = infoData?.optBoolean("is_admin", false) == true ||
                        infoData?.optInt("is_admin", 0) == 1,
                )
                AppGraph.authRepository.adoptExternalAccount(
                    account = account,
                    password = password,
                    trustHost = true,
                    preferredHistoryDomain = fnId,
                )
                setResult(RESULT_OK)
                finish()
            } catch (error: Throwable) {
                completing = false
                status.text = "登录验证失败：${error.message ?: "网络错误"}"
            }
        }
    }

    private fun handleBridge(message: String) {
        if (completing || exchanging) return
        val json = runCatching { JSONObject(message) }.getOrNull() ?: return
        val cookieFromPage = json.optString("cookie").trim()
        if (cookieFromPage.isNotBlank()) {
            capturedCookieHeader = cookieFromPage
        }
        when (json.optString("type")) {
            "Status" -> {
                val hint = json.optString("text").trim()
                if (hint.isNotBlank() && !completing && !exchanging) {
                    status.text = hint
                }
            }
            "Response" -> {
                val code = json.optString("code").takeIf { it.isNotBlank() }
                    ?: runCatching { JSONObject(json.optString("body")).optJSONObject("data")?.optString("code") }.getOrNull()
                if (!code.isNullOrBlank()) {
                    exchangeAuthCode(code)
                }
            }
            "DesktopSession" -> {
                // fnOS desktop loaded after login -> try cookie first, then fetch sys/config via API.
                if (sysConfigHandled) return
                val pageUrl = json.optString("pageUrl").ifBlank { webView.url.orEmpty() }
                scope.launch {
                    tryCompleteFromSession()
                    if (completing || exchanging || sysConfigHandled) return@launch
                    fetchSysConfigFallback(pageUrl, cookieFromPage)
                }
            }
            "SysConfig" -> {
                if (sysConfigHandled) return
                val body = json.optString("body")
                val pageUrl = json.optString("pageUrl").ifBlank { webView.url.orEmpty() }
                scope.launch {
                    // Prefer already-valid media token before navigating to /signin.
                    tryCompleteFromSession()
                    if (completing || exchanging || sysConfigHandled) return@launch
                    handleSysConfigPayload(body, pageUrl, cookieFromPage)
                }
            }
        }
    }

    private suspend fun fetchSysConfigFallback(pageUrl: String, pageCookie: String) {
        if (sysConfigHandled || completing || exchanging) return
        val targetBase = AuthRepositoryImpl.resolveFnConnectBaseUrl(pageUrl, fnConnectUrl)
        val mergedCookie = mergeCookiePairs(
            listOfNotNull(
                pageCookie.takeIf { it.isNotBlank() },
                CookieManager.getInstance().getCookie(targetBase),
                CookieManager.getInstance().getCookie(fnConnectUrl),
            ),
        )
        val outcome = AppGraph.http.call(
            baseUrl = targetBase,
            path = "/v/api/v1/sys/config",
            method = "GET",
            token = "",
            accessCookie = mergedCookie,
            trustAll = true,
            isFnConnect = AuthRepositoryImpl.isFnConnectHost(targetBase),
        )
        if (outcome.isSuccessful && outcome.body.trimStart().startsWith("{")) {
            handleSysConfigPayload(outcome.body, pageUrl, mergedCookie)
        }
    }

    private fun handleSysConfigPayload(body: String, pageUrl: String, pageCookie: String) {
        if (sysConfigHandled || completing || exchanging) return
        if (!body.trimStart().startsWith("{")) return
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return
        val data = root.optJSONObject("data") ?: return
        val oauth = data.optJSONObject("nas_oauth") ?: return
        val appId = oauth.optString("app_id").trim()
        val oauthUrl = oauth.optString("url").trim()
        if (appId.isBlank()) return

        var targetBase = if (oauthUrl.isNotBlank() && oauthUrl != "://") {
            oauthUrl.trimEnd('/')
        } else {
            AuthRepositoryImpl.resolveFnConnectBaseUrl(pageUrl, fnConnectUrl)
        }
        // If NAS returned bare `https://5ddd.com` without `/<fnId>`, restore the relay path.
        if (targetBase.equals("https://5ddd.com", ignoreCase = true) ||
            targetBase.equals("http://5ddd.com", ignoreCase = true)
        ) {
            targetBase = fnConnectUrl
        }
        if (targetBase.isBlank()) return

        sysConfigHandled = true
        baseUrl = targetBase

        val cookieManager = CookieManager.getInstance()
        val effectiveCookie = pageCookie.ifBlank { capturedCookieHeader }
        if (effectiveCookie.isNotBlank()) {
            effectiveCookie.split(';').map { it.trim() }.filter { it.contains('=') }.forEach { pair ->
                cookieManager.setCookie(targetBase, "$pair; path=/")
            }
        }
        val secureSuffix = if (targetBase.startsWith("https://")) "; secure" else ""
        cookieManager.setCookie(targetBase, "mode=relay; path=/$secureSuffix")
        cookieManager.flush()

        val redirect = "$targetBase/v/oauth/result"
        val signin = "$targetBase/signin?client_id=$appId&redirect_uri=${URLEncoder.encode(redirect, "UTF-8")}"
        status.text = "正在完成飞牛影视授权…"
        webView.loadUrl(signin)
    }

    private fun injectionScript(): String {
        val user = JSONObject.quote(username)
        val pass = JSONObject.quote(password)
        val code = JSONObject.quote(accessCode)
        return """
            (function() {
              if (window.__fntvWebInjected) return;
              window.__fntvWebInjected = true;
              var U = $user, P = $pass, A = $code;
              var sysConfigTimer = null;
              var sysConfigRequested = false;
              var lastStatusSent = '';

              function post(o) {
                try { o.cookie = document.cookie || ""; FntvWebBridge.postMessage(JSON.stringify(o)); } catch (e) {}
              }
              function sendStatus(text) {
                if (!text || text === lastStatusSent) return;
                lastStatusSent = text;
                post({ type: 'Status', text: text });
              }
              function setVal(el, v) {
                var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                setter.call(el, v);
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              }
              function isAccessCodePage() {
                var input = document.querySelector('#access-code-input,input[name="access-code"]');
                var title = document.querySelector('#page-title');
                return !!(input && title && (title.textContent || '').indexOf('访问码') >= 0);
              }
              function isLoginRoute() {
                var href = String(location.href || '');
                if (href.indexOf('/signin') >= 0) return false;
                if (href.indexOf('/login') >= 0) return true;
                var p = document.querySelector('#password,input[name="password"],input[type="password"]');
                return !!(p && p.offsetParent !== null);
              }
              function handleAccessCode() {
                if (!isAccessCodePage()) return true;
                if (!A) {
                  sendStatus('请在页面中输入飞牛访问码…');
                  return false;
                }
                if (window.__fntvCodeSubmitted) return false;
                var input = document.querySelector('#access-code-input,input[name="access-code"]');
                if (!input) return false;
                setVal(input, A);
                window.__fntvCodeSubmitted = true;
                sendStatus('正在提交访问码…');
                var form = input.closest('form');
                if (form) {
                  if (form.requestSubmit) form.requestSubmit();
                  else {
                    var b = form.querySelector('button[type="submit"],input[type="submit"]');
                    if (b) b.click();
                  }
                }
                return false;
              }
              function handleLoginForm() {
                if (!isLoginRoute()) return;
                if (window.__fntvLoginSubmitted) return;
                var u = document.querySelector('#username,input[name="username"],input[autocomplete="username"]');
                var p = document.querySelector('#password,input[name="password"],input[type="password"]');
                if (!U || !P) {
                  sendStatus('请在页面中输入飞牛账号与密码完成登录…');
                  return;
                }
                if (u && p) {
                  setVal(u, U);
                  setVal(p, P);
                  window.__fntvLoginSubmitted = true;
                  sendStatus('正在自动登录飞牛账号…');
                  setTimeout(function() {
                    var b = document.querySelector('button[type="submit"]');
                    if (b && !b.disabled) b.click();
                  }, 300);
                }
              }
              function handleAuthorize() {
                if (window.__fntvAuthClicked) return;
                if (String(location.href || '').indexOf('/signin') < 0) return;
                var buttons = document.querySelectorAll('button');
                for (var i = 0; i < buttons.length; i++) {
                  var t = buttons[i].innerText || '';
                  if (/授权|允许|同意/.test(t) && !buttons[i].disabled) {
                    window.__fntvAuthClicked = true;
                    sendStatus('正在自动确认飞牛影视授权…');
                    buttons[i].click();
                    break;
                  }
                }
              }
              function maybeFetchSysConfig() {
                if (sysConfigRequested) return;
                var href = String(location.href || '');
                // CRITICAL: NEVER trigger /v/api/v1/sys/config -> /signin redirect while still on
                // /login, /signin, or access-code gate! That was the cause of double login.
                if (isAccessCodePage() || isLoginRoute() || href.indexOf('/signin') >= 0) return;
                if (sysConfigTimer) return;
                sysConfigTimer = setTimeout(function() {
                  sysConfigTimer = null;
                  if (sysConfigRequested) return;
                  var nowHref = String(location.href || '');
                  if (isAccessCodePage() || isLoginRoute() || nowHref.indexOf('/signin') >= 0) return;
                  sysConfigRequested = true;
                  fetch('/v/api/v1/sys/config', { credentials: 'include' })
                    .then(function(r) {
                      var ct = (r.headers && r.headers.get('content-type')) || '';
                      if (!r.ok || ct.indexOf('application/json') < 0) {
                        throw new Error('non-json sys/config');
                      }
                      return r.text();
                    })
                    .then(function(text) {
                      post({ type: 'SysConfig', url: '/v/api/v1/sys/config', body: text, pageUrl: String(location.href || '') });
                    })
                    .catch(function() {
                      sysConfigRequested = false;
                    });
                }, 1500);
              }
              function hook() {
                if (window.__fntvHooked) return;
                window.__fntvHooked = true;
                var originalFetch = window.fetch;
                window.fetch = function(input, init) {
                  var url = typeof input === 'string' ? input : ((input && input.url) || '');
                  if (url.indexOf('/sac/rpcproxy/v1/new-user-guide/status') >= 0) {
                    post({ type: 'DesktopSession', url: url, pageUrl: String(location.href || '') });
                  }
                  return originalFetch.apply(this, arguments).then(function(response) {
                    if (url.indexOf('/oauthapi/authorize') >= 0) {
                      response.clone().text().then(function(text) {
                        var code = '';
                        try { var json = JSON.parse(text || '{}'); code = String((json.data || {}).code || ''); } catch (e) {}
                        post({ type: 'Response', url: url, code: code, body: text || '' });
                      });
                    }
                    return response;
                  });
                };
                var originalOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                  this.__fntvUrl = url;
                  return originalOpen.apply(this, arguments);
                };
                var originalSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.send = function() {
                  var xhr = this;
                  if (xhr.__fntvUrl && xhr.__fntvUrl.indexOf('/sac/rpcproxy/v1/new-user-guide/status') >= 0) {
                    post({ type: 'DesktopSession', url: xhr.__fntvUrl, pageUrl: String(location.href || '') });
                  }
                  xhr.addEventListener('load', function() {
                    if (xhr.__fntvUrl && xhr.__fntvUrl.indexOf('/oauthapi/authorize') >= 0) {
                      var code = '';
                      try { var json = JSON.parse(xhr.responseText || '{}'); code = String((json.data || {}).code || ''); } catch (e) {}
                      post({ type: 'Response', url: xhr.__fntvUrl, code: code, body: xhr.responseText || '' });
                    }
                  });
                  return originalSend.apply(this, arguments);
                };
              }
              hook();
              function tick() {
                if (!handleAccessCode()) return;
                handleLoginForm();
                handleAuthorize();
                maybeFetchSysConfig();
              }
              tick();
              setInterval(tick, 500);
            })();
        """.trimIndent()
    }

    private fun filterGatewayCookies(raw: String): String {
        return raw.split(';')
            .map { it.trim() }
            .filter { it.contains('=') }
            .filterNot { pair ->
                val name = pair.substringBefore('=').trim().lowercase()
                name == "trim-mc-token" || name == "authorization"
            }
            .joinToString("; ")
    }

    private fun mergeCookiePairs(cookieHeaders: List<String>): String {
        val map = LinkedHashMap<String, String>()
        cookieHeaders.asSequence()
            .flatMap { it.split(';').asSequence() }
            .map { it.trim() }
            .filter { it.contains('=') }
            .forEach { pair ->
                val name = pair.substringBefore('=').trim()
                val value = pair.substringAfter('=', "").trim()
                if (name.isNotEmpty() && !map.containsKey(name)) {
                    map[name] = value
                }
            }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun postMessage(message: String) {
            runOnUiThread { handleBridge(message) }
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FnIdLoginActivity"
        const val EXTRA_FN_ID = "fn_id"
        const val EXTRA_USERNAME = "username"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_ACCESS_CODE = "access_code"

        fun intent(context: Context, fnId: String, username: String, password: String, accessCode: String): Intent {
            val normalizedFnId = AuthRepositoryImpl.extractFnId(fnId) ?: fnId.trim()
            return Intent(context, FnIdLoginActivity::class.java).apply {
                putExtra(EXTRA_FN_ID, normalizedFnId)
                putExtra(EXTRA_USERNAME, username)
                putExtra(EXTRA_PASSWORD, password)
                putExtra(EXTRA_ACCESS_CODE, accessCode)
            }
        }
    }
}
