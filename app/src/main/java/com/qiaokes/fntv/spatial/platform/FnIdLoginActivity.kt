package com.qiaokes.fntv.spatial.platform

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.view.WindowCompat
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A standalone browser window. The NAS website owns sign-in and video playback. */
class FnIdLoginActivity : ComponentActivity() {
    private lateinit var entry: HttpUrl
    private lateinit var root: FrameLayout
    private lateinit var page: FrameLayout
    private lateinit var source: TextView
    private lateinit var progress: ProgressBar
    private lateinit var failure: LinearLayout
    private lateinit var message: TextView
    private var browser: WebView? = null
    private var video: View? = null
    private var videoCallback: WebChromeClient.CustomViewCallback? = null
    private var hiddenBars = 0

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = intent.getStringExtra(EXTRA_URL)?.let(::entryUrl)
        if (start == null) {
            Toast.makeText(this, "网页地址无效，请检查服务器地址。", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        entry = start
        // The inherited translucent fullscreen theme otherwise prevents resizing for the PICO IME.
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        createWindow()
        onBackPressedDispatcher.addCallback(this) { navigateBack() }
        openEntry()
    }

    private fun createWindow() {
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = if (video == null) WindowInsets.Type.systemBars() else 0
                val space = insets.getInsets(bars or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(space.left, space.top, space.right, space.bottom)
                WindowInsets.CONSUMED
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        source = TextView(this).apply {
            textSize = 15f
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setOnClickListener {
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            }
        }
        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xfff1f5fa.toInt())
            addView(action("返回", ::navigateBack))
            addView(source, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(action("刷新") {
                val current = browser
                if (current == null || failure.visibility == View.VISIBLE) openEntry() else current.reload()
            })
            addView(action("浏览器打开", ::openInBrowser))
            addView(action("关闭") { finish() })
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        message = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(Color.DKGRAY)
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        failure = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            addView(message)
            addView(action("重试", ::openEntry))
        }
        page = FrameLayout(this).apply { addView(failure) }
        content.addView(toolbar, MATCH_PARENT, WRAP_CONTENT)
        content.addView(progress, MATCH_PARENT, dp(3))
        content.addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(content)
        setContentView(root)
    }

    private fun action(label: String, run: () -> Unit) =
        Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 16f
            minWidth = dp(60)
            minHeight = dp(52)
            setPadding(dp(12), 0, dp(12), 0)
            setTextColor(0xff1557a6.toInt())
            setOnClickListener { run() }
        }

    private fun dp(size: Int) = (size * resources.displayMetrics.density + 0.5f).toInt()

    private fun openEntry() {
        showSource(entry)
        failure.visibility = View.GONE
        val current = browser ?: try {
            createBrowser().also {
                browser = it
                page.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        } catch (_: RuntimeException) {
            showFailure("系统网页组件不可用，可尝试用浏览器打开。")
            return
        }
        current.visibility = View.VISIBLE
        current.requestFocus()
        current.loadUrl(entry.toString())
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createBrowser() = WebView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
        }
        webViewClient = PageClient()
        webChromeClient = VideoClient()
    }

    private fun showSource(origin: HttpUrl) {
        val address = origin.newBuilder().encodedPath("/").build().toString().removeSuffix("/")
        source.text = if (origin.isHttps) address else "未加密  $address"
        source.setTextColor(if (origin.isHttps) 0xff203447.toInt() else 0xffa33300.toInt())
    }

    private fun showFailure(reason: String) {
        exitVideo()
        progress.visibility = View.INVISIBLE
        browser?.visibility = View.INVISIBLE
        message.text = reason
        failure.visibility = View.VISIBLE
    }

    // Keep authentication redirects inside WebView. Plain HTTP is only valid on the
    // exact host and port the user explicitly opened over HTTP.
    private fun allowedOrigin(uri: Uri): HttpUrl? {
        val target = originOf(uri) ?: return null
        return target.takeIf {
            it.isHttps || (!entry.isHttps && it.host == entry.host && it.port == entry.port)
        }
    }

    private inner class PageClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val blocked = allowedOrigin(request.url) == null
            if (blocked && request.isForMainFrame) {
                Toast.makeText(this@FnIdLoginActivity, "已阻止不安全的跳转。", Toast.LENGTH_SHORT).show()
            }
            return blocked
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            val origin = allowedOrigin(Uri.parse(url))
            if (origin == null) {
                view.stopLoading()
                showFailure("无法打开这个网页地址。")
                return
            }
            showSource(origin)
            failure.visibility = View.GONE
            view.visibility = View.VISIBLE
            progress.visibility = View.VISIBLE
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            allowedOrigin(Uri.parse(url))?.let(::showSource)
        }

        override fun onPageFinished(view: WebView, url: String) {
            progress.visibility = View.INVISIBLE
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            showFailure("无法验证网站证书，已停止连接。请检查服务器证书和设备时间。")
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            showFailure(
                if (error.errorCode == ERROR_FAILED_SSL_HANDSHAKE) "安全连接失败，请检查服务器证书。"
                else "网页连接失败，请检查网络和服务器地址后重试。",
            )
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && (response.statusCode == 404 || response.statusCode >= 500)) {
                showFailure("网页暂时不可用（HTTP ${response.statusCode}）。请检查地址后重试。")
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (browser === view) {
                browser = null
                page.removeView(view)
                view.destroy()
                showFailure("网页进程已退出，请重新打开。")
            }
            return true
        }
    }

    private inner class VideoClient : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress.progress = newProgress
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (video != null) {
                callback.onCustomViewHidden()
                return
            }
            video = view
            videoCallback = callback
            val insets = root.rootWindowInsets
            hiddenBars = 0
            for (type in intArrayOf(WindowInsets.Type.statusBars(), WindowInsets.Type.navigationBars())) {
                if (insets?.isVisible(type) == true) hiddenBars = hiddenBars or type
            }
            window.insetsController?.hide(WindowInsets.Type.ime() or hiddenBars)
            root.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            view.requestFocus()
            root.requestApplyInsets()
        }

        override fun onHideCustomView() = exitVideo()

        override fun onCloseWindow(window: WebView) {
            if (window === browser) finish()
        }
    }

    private fun exitVideo() {
        val view = video ?: return
        video = null
        root.removeView(view)
        if (hiddenBars != 0) window.insetsController?.show(hiddenBars)
        val callback = videoCallback
        videoCallback = null
        callback?.onCustomViewHidden()
        root.requestApplyInsets()
        browser?.requestFocus()
    }

    private fun navigateBack() {
        val current = browser
        when {
            root.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true ->
                window.insetsController?.hide(WindowInsets.Type.ime())
            video != null -> exitVideo()
            current != null && current.canGoBack() -> current.goBack()
            else -> finish()
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            navigateBack()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun openInBrowser() {
        // Only send the initial, user-selected site. Never forward intermediate page addresses.
        val action = Intent(Intent.ACTION_VIEW, Uri.parse(entry.toString())).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            startActivity(Intent.createChooser(action, "用浏览器打开初始页面"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "未找到可用的浏览器。", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        browser?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        browser?.onResume()
    }

    override fun onDestroy() {
        exitVideo()
        browser?.let {
            browser = null
            page.removeView(it)
            it.stopLoading()
            it.webChromeClient = null
            it.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URL = "web_entry"

        fun intent(context: Context, url: String): Intent =
            Intent(context, FnIdLoginActivity::class.java).putExtra(EXTRA_URL, url)

        private fun originOf(uri: Uri): HttpUrl? {
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val authority = uri.encodedAuthority ?: return null
            if (authority.isEmpty() || authority.any { it <= ' ' || it in "@%\\/?#" }) return null
            return "$scheme://$authority/".toHttpUrlOrNull()
        }

        private fun entryUrl(raw: String): HttpUrl? {
            if (raw.any { it <= ' ' || it in "?#\\" }) return null
            val origin = originOf(Uri.parse(raw)) ?: return null
            val url = raw.toHttpUrlOrNull() ?: return null
            return url.takeIf {
                it.host == origin.host && it.port == origin.port && it.encodedPath.endsWith("/v/")
            }
        }
    }
}
