package com.xdrop.downloader.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.xdrop.downloader.core.WebViewMediaFetcher
import com.xdrop.downloader.core.XAuthManager
import com.xdrop.downloader.databinding.ActivityXLoginBinding

/**
 * Opens X's real login page in a WebView, supports OAuth popups (window.open)
 * for Google/Apple SSO via child WebViews sharing the same CookieManager,
 * and automatically captures/syncs session cookies the instant auth_token + ct0 appear.
 */
class XLoginActivity : AppCompatActivity() {

    private lateinit var b: ActivityXLoginBinding
    private val handler = Handler(Looper.getMainLooper())
    private var completed = false
    private var currentUrlIndex = 0
    private var popupWebView: WebView? = null
    private var slowHintScheduled = false

    private val cookiePoller = object : Runnable {
        override fun run() {
            if (completed || isFinishing) return
            if (checkAndCompleteLogin()) return
            handler.postDelayed(this, 900L)
        }
    }

    private val slowHintRunnable = Runnable {
        slowHintScheduled = false
        if (completed || isFinishing || popupWebView != null) return@Runnable
        b.loginWebView.evaluateJavascript(
            "(function(){ return (document.body && document.body.innerText || '').trim().length; })()"
        ) { value ->
            val len = value?.trim()?.toIntOrNull() ?: -1
            if (len == 0 && !completed && !isFinishing) {
                b.tvLoginStatus.text = "로딩 지연 — 상단 '새로고침'을 눌러보세요"
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityXLoginBinding.inflate(layoutInflater)
        setContentView(b.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    popupWebView?.canGoBack() == true -> popupWebView?.goBack()
                    popupWebView != null -> closePopupWebView()
                    b.loginWebView.canGoBack() -> b.loginWebView.goBack()
                    else -> finish()
                }
            }
        })

        b.btnLoginClose.setOnClickListener { finish() }
        b.btnLoginReload.setOnClickListener {
            closePopupWebView()
            loadUrlAt(currentUrlIndex, clearCache = true)
        }
        b.btnRetryLogin.setOnClickListener {
            closePopupWebView()
            loadUrlAt(currentUrlIndex, clearCache = true)
        }
        b.btnTryAltUrl.setOnClickListener {
            closePopupWebView()
            currentUrlIndex = (currentUrlIndex + 1) % LOGIN_URLS.size
            loadUrlAt(currentUrlIndex, clearCache = true)
        }

        configureWebView(b.loginWebView)
        b.loginWebView.webChromeClient = createChromeClient(isPopup = false)
        b.loginWebView.webViewClient = createWebViewClient(isPopup = false)

        if (XAuthManager.flushAndSync()) {
            b.tvLoginStatus.text = "이미 연동됨 · 다른 계정으로 바꾸려면 로그인하세요"
        }

        loadUrlAt(0, clearCache = false)
        handler.postDelayed(cookiePoller, 1200L)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.setBackgroundColor(Color.parseColor("#0A0B0E"))
        wv.settings.apply {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(true)
            userAgentString = WebViewMediaFetcher.resolveRealUserAgent(userAgentString)
        }
    }

    private fun createChromeClient(isPopup: Boolean): WebChromeClient {
        return object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                b.loginProgress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                b.loginProgress.progress = newProgress
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Handle window.open() popups required by Google / Apple SSO
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                closePopupWebView()
                val child = WebView(this@XLoginActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                configureWebView(child)
                child.webChromeClient = createChromeClient(isPopup = true)
                child.webViewClient = createWebViewClient(isPopup = true)
                popupWebView = child
                b.loginWebViewContainer.addView(child)
                b.tvLoginStatus.text = "외부 계정 인증 중… (닫으려면 뒤로가기)"

                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (isPopup || window == popupWebView) {
                    closePopupWebView()
                }
                checkAndCompleteLogin()
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    private fun createWebViewClient(isPopup: Boolean): WebViewClient {
        return object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri: Uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val fullUrl = url.orEmpty()
                val hostPath = fullUrl.removePrefix("https://").take(46)
                if (hostPath.isNotBlank()) {
                    b.tvLoginStatus.text = hostPath
                }

                // Detect Google's WebView OAuth block clearly so user knows to use email/ID login
                if (fullUrl.contains("accounts.google.com", ignoreCase = true)) {
                    view?.evaluateJavascript(
                        "(function(){ var t = (document.body && document.body.innerText) || ''; " +
                            "return t.indexOf('disallowed_useragent') !== -1 || t.indexOf('안전하지 않을 수') !== -1 || t.indexOf('may not be secure') !== -1; })()"
                    ) { res ->
                        if (res == "true" && !isFinishing) {
                            Toast.makeText(
                                this@XLoginActivity,
                                "Google 보안 정책상 인앱 로그인이 차단됩니다. X 이메일/아이디 로그인을 이용해 주세요.",
                                Toast.LENGTH_LONG
                            ).show()
                            b.tvLoginStatus.text = "Google 차단됨 · X 이메일/아이디 로그인 권장"
                            if (isPopup) closePopupWebView()
                        }
                    }
                }

                checkAndCompleteLogin()
                if (!isPopup) scheduleSlowHint()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val code = error?.errorCode ?: 0
                    val desc = error?.description?.toString().orEmpty()
                    if (isPopup) {
                        closePopupWebView()
                        Toast.makeText(this@XLoginActivity, "외부 로그인 창 오류 ($code): $desc", Toast.LENGTH_LONG).show()
                    } else {
                        showError("연결 오류 ($code): $desc")
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (isPopup) {
                        closePopupWebView()
                    } else {
                        showError("WebView 렌더링 프로세스가 종료되었습니다.\n'다시 시도'를 눌러주세요.")
                    }
                }
                return true
            }
        }
    }

    private fun closePopupWebView() {
        val child = popupWebView ?: return
        popupWebView = null
        b.loginWebViewContainer.removeView(child)
        child.stopLoading()
        child.destroy()
        b.tvLoginStatus.text = "x.com 로그인 페이지"
    }

    private fun loadUrlAt(index: Int, clearCache: Boolean) {
        handler.removeCallbacks(slowHintRunnable)
        slowHintScheduled = false
        b.loginErrorView.visibility = View.GONE
        b.loginWebView.visibility = View.VISIBLE

        val url = LOGIN_URLS[index]
        b.tvLoginStatus.text = "불러오는 중: ${url.removePrefix("https://")}"
        if (clearCache) {
            b.loginWebView.clearCache(true)
        }
        b.loginWebView.loadUrl(url)
    }

    private fun scheduleSlowHint() {
        if (slowHintScheduled || completed) return
        slowHintScheduled = true
        handler.postDelayed(slowHintRunnable, 10_000L)
    }

    private fun showError(message: String) {
        b.tvLoginErrorDetail.text = message
        b.loginErrorView.visibility = View.VISIBLE
        b.tvLoginStatus.text = "로그인 화면 오류 — 아래 버튼으로 재시도"
    }

    private fun checkAndCompleteLogin(): Boolean {
        if (completed) return true
        val loggedIn = XAuthManager.flushAndSync()
        if (loggedIn) {
            completed = true
            handler.removeCallbacks(cookiePoller)
            handler.removeCallbacks(slowHintRunnable)
            closePopupWebView()
            Toast.makeText(
                this,
                "X 계정 연동 완료! 이제 쿠키를 자동으로 처리합니다.",
                Toast.LENGTH_SHORT
            ).show()
            setResult(RESULT_OK)
            finish()
            return true
        }
        return false
    }

    override fun onDestroy() {
        handler.removeCallbacks(cookiePoller)
        handler.removeCallbacks(slowHintRunnable)
        closePopupWebView()
        b.loginWebView.stopLoading()
        b.loginWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private val LOGIN_URLS = listOf(
            "https://x.com/login",
            "https://x.com/i/flow/login",
            "https://x.com/"
        )
    }
}
