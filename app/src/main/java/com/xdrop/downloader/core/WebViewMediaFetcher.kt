package com.xdrop.downloader.core

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.xdrop.downloader.data.MediaItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Loads X pages in a hidden WebView backed by the app's shared CookieManager session
 * and intercepts X's live GraphQL JSON responses (TweetDetail, TweetResultByRestId,
 * UserMedia, UserTweets). Because X's own JS performs the request, GraphQL query IDs
 * and transaction headers are always fresh automatically.
 */
class WebViewMediaFetcher(private val appContext: Context) {

    private val mutex = Mutex()

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchPostMedia(
        statusId: String,
        authorHint: String? = null,
        includeQuote: Boolean = false
    ): List<MediaItem> = mutex.withLock {
        val result = CompletableDeferred<List<MediaItem>>()
        val user = authorHint?.takeIf { it.isNotBlank() } ?: "i"
        val targetUrl = "https://x.com/$user/status/$statusId"

        var webView: WebView? = null
        try {
            withContext(Dispatchers.Main) {
                val wv = createConfiguredWebView(appContext)
                webView = wv

                wv.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onGraphQlResponse(url: String, body: String) {
                            if (result.isCompleted) return
                            if (!url.contains("Tweet", ignoreCase = true)) return
                            val items = XGraphQlParser.extractPostMedia(
                                rawJson = body,
                                targetStatusId = statusId,
                                includeQuote = includeQuote
                            )
                            if (items.isNotEmpty()) {
                                result.complete(items)
                            }
                        }
                    },
                    "XDropBridge"
                )

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        view?.evaluateJavascript(HOOK_JS, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        view?.evaluateJavascript(HOOK_JS, null)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = false
                }

                wv.loadUrl(targetUrl)
            }

            // Re-inject briefly in case SPA redirects before hook sticks
            val fetched = withTimeoutOrNull(POST_TIMEOUT_MS) {
                result.await()
            }
            fetched.orEmpty()
        } finally {
            XAuthManager.flushAndSync()
            withContext(Dispatchers.Main) {
                webView?.stopLoading()
                webView?.removeJavascriptInterface("XDropBridge")
                webView?.destroy()
                webView = null
            }
        }
    }

    /**
     * Loads https://x.com/{username}/media in a hidden WebView and progressively scrolls
     * to capture UserMedia GraphQL pages using the user's authenticated cookie session.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchUserMediaStream(
        screenName: String,
        maxPosts: Int,
        includeQuote: Boolean,
        onStatus: (String) -> Unit,
        onPage: suspend (List<MediaItem>, postsScanned: Int) -> Unit
    ): Int = mutex.withLock {
        val targetUrl = "https://x.com/$screenName/media"
        val seenMediaIds = HashSet<String>()
        val seenStatusIds = HashSet<String>()
        val pendingQueue = ArrayDeque<List<MediaItem>>()
        val queueLock = Any()

        var webView: WebView? = null
        var lastNewDataAt = System.currentTimeMillis()
        var pageCount = 0

        try {
            withContext(Dispatchers.Main) {
                val wv = createConfiguredWebView(appContext)
                webView = wv

                wv.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onGraphQlResponse(url: String, body: String) {
                            if (!url.contains("UserMedia", ignoreCase = true) &&
                                !url.contains("UserVideo", ignoreCase = true) &&
                                !url.contains("UserTweets", ignoreCase = true)
                            ) return
                            val items = XGraphQlParser.extractUserMedia(
                                rawJson = body,
                                targetScreenName = screenName,
                                includeQuote = includeQuote
                            )
                            if (items.isEmpty()) return
                            val fresh = ArrayList<MediaItem>()
                            synchronized(queueLock) {
                                for (item in items) {
                                    if (seenMediaIds.add(item.id)) {
                                        item.statusId?.let { seenStatusIds.add(it) }
                                        fresh.add(item)
                                    }
                                }
                                if (fresh.isNotEmpty()) {
                                    pendingQueue.addLast(fresh)
                                    lastNewDataAt = System.currentTimeMillis()
                                }
                            }
                        }
                    },
                    "XDropBridge"
                )

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        view?.evaluateJavascript(HOOK_JS, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        view?.evaluateJavascript(HOOK_JS, null)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = false
                }

                wv.loadUrl(targetUrl)
            }

            onStatus("@$screenName 로그인 세션으로 미디어 스캔 중…")
            val mainHandler = Handler(Looper.getMainLooper())
            var scrolls = 0

            while (true) {
                val batch = synchronized(queueLock) {
                    if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
                }
                if (batch != null) {
                    pageCount++
                    val scanned = synchronized(queueLock) { seenStatusIds.size }
                    onStatus("@$screenName 로그인 세션 스캔 중 (페이지 $pageCount · 게시물 $scanned)")
                    onPage(batch, scanned)
                    if (maxPosts > 0 && scanned >= maxPosts) break
                    continue
                }

                val idleMs = System.currentTimeMillis() - lastNewDataAt
                val idleLimit = if (pageCount == 0) USER_INITIAL_TIMEOUT_MS else USER_IDLE_TIMEOUT_MS
                if (idleMs > idleLimit) break
                if (scrolls >= MAX_SCROLLS) break

                // Trigger scroll to load next UserMedia page
                scrolls++
                mainHandler.post {
                    webView?.evaluateJavascript(
                        "window.scrollTo(0, document.body.scrollHeight);",
                        null
                    )
                }
                delay(1500L)
            }

            synchronized(queueLock) { seenStatusIds.size }
        } finally {
            XAuthManager.flushAndSync()
            withContext(Dispatchers.Main) {
                webView?.stopLoading()
                webView?.removeJavascriptInterface("XDropBridge")
                webView?.destroy()
                webView = null
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(context: Context): WebView {
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.loadsImagesAutomatically = false
            settings.blockNetworkImage = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.userAgentString = resolveRealUserAgent(settings.userAgentString)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        }
    }

    companion object {
        private const val POST_TIMEOUT_MS = 22_000L
        private const val USER_INITIAL_TIMEOUT_MS = 20_000L
        private const val USER_IDLE_TIMEOUT_MS = 12_000L
        private const val MAX_SCROLLS = 120

        private val VERSION_TOKEN_REGEX = Regex("""Version/\d+\.\d+\s+""")

        /**
         * Preserves the device's real Chrome version so User-Agent matches Sec-CH-UA
         * client hints, removing only WebView marker tokens (; wv and Version/x.x).
         */
        fun resolveRealUserAgent(rawDefaultUa: String?): String {
            val base = rawDefaultUa.orEmpty().trim()
            if (base.isBlank()) {
                return "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
            }
            return base
                .replace("; wv", "")
                .replace(VERSION_TOKEN_REGEX, "")
                .replace(Regex("""\s{2,}"""), " ")
                .trim()
        }

        private const val HOOK_JS = """
            (function() {
                if (window.__xdropHooked) return;
                window.__xdropHooked = true;
                function shouldCapture(url) {
                    return url && (url.indexOf('/graphql/') !== -1) &&
                        (url.indexOf('TweetDetail') !== -1 ||
                         url.indexOf('TweetResultByRestId') !== -1 ||
                         url.indexOf('TweetResultById') !== -1 ||
                         url.indexOf('UserMedia') !== -1 ||
                         url.indexOf('UserVideo') !== -1 ||
                         url.indexOf('UserTweets') !== -1);
                }
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__xdropUrl = String(url || '');
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    var self = this;
                    if (shouldCapture(self.__xdropUrl)) {
                        self.addEventListener('load', function() {
                            try {
                                if (self.status >= 200 && self.status < 300 && self.responseText) {
                                    window.XDropBridge.onGraphQlResponse(self.__xdropUrl, self.responseText);
                                }
                            } catch (e) {}
                        });
                    }
                    return origSend.apply(this, arguments);
                };
                if (window.fetch) {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        var url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                        return origFetch.apply(this, arguments).then(function(resp) {
                            try {
                                if (shouldCapture(url) && resp && resp.ok) {
                                    resp.clone().text().then(function(text) {
                                        if (text) window.XDropBridge.onGraphQlResponse(url, text);
                                    }).catch(function() {});
                                }
                            } catch (e) {}
                            return resp;
                        });
                    };
                }
            })();
        """
    }
}
