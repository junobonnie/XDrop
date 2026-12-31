package com.xdrop.downloader.core

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Automatically manages X session cookies via Android's shared WebView CookieManager.
 * Users sign in once through XLoginActivity; auth_token and ct0 stay synced and refreshed
 * automatically without ever manually copying or pasting cookie strings.
 */
object XAuthManager {
    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    fun refreshState(): Boolean {
        val loggedIn = hasRequiredCookies()
        _isLoggedIn.value = loggedIn
        return loggedIn
    }

    fun hasRequiredCookies(): Boolean {
        val cookie = getCookieHeader("https://x.com").orEmpty()
        return extractCookieValue(cookie, "auth_token").isNotBlank() &&
            extractCookieValue(cookie, "ct0").isNotBlank()
    }

    fun getCookieHeader(url: String = "https://x.com"): String? {
        return runCatching {
            CookieManager.getInstance().getCookie(url)
                ?.takeIf { it.isNotBlank() }
                ?: CookieManager.getInstance().getCookie("https://twitter.com")
                    ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun getCsrfToken(): String {
        return extractCookieValue(getCookieHeader("https://x.com").orEmpty(), "ct0")
    }

    fun flushAndSync(): Boolean {
        runCatching { CookieManager.getInstance().flush() }
        return refreshState()
    }

    fun clearSession() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies { cm.flush() }
        }
        _isLoggedIn.value = false
    }

    fun init(context: Context) {
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            refreshState()
        }
    }

    internal fun extractCookieValue(cookieHeader: String, name: String): String {
        if (cookieHeader.isBlank()) return ""
        val prefix = "$name="
        return cookieHeader.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.substringAfter(prefix)
            ?.trim()
            .orEmpty()
    }
}
