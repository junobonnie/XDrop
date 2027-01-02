package com.xdrop.downloader.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub Releases for a newer XDrop version on startup (or manually from Settings).
 *
 * Uses the GitHub REST API first to read release notes and direct `.apk` asset URLs,
 * and falls back to the rate-limit-free `/releases/latest` HTTP redirect if the API
 * returns 403/429 on shared IPs.
 */
object UpdateChecker {
    const val REPO_OWNER = "junobonnie"
    const val REPO_NAME = "XDrop"
    const val LATEST_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val LATEST_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val htmlUrl: String,
        val apkDownloadUrl: String? = null,
        val apkFileName: String? = null,
        val releaseNotes: String = ""
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestTag: String?) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    private val apiClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val noRedirectClient by lazy {
        apiClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun checkLatest(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        val fromApi = runCatching { fetchFromApi(currentVersion) }.getOrNull()
        val release = fromApi ?: runCatching { fetchFromRedirect(currentVersion) }.getOrNull()
            ?: return@withContext CheckResult.Failed("네트워크 또는 서버 응답 오류")

        if (isNewerVersion(release.tagName, currentVersion)) {
            CheckResult.UpdateAvailable(release)
        } else {
            CheckResult.UpToDate(currentVersion = currentVersion, latestTag = release.tagName)
        }
    }

    private fun fetchFromApi(currentVersion: String): ReleaseInfo? {
        val req = Request.Builder()
            .url(LATEST_API_URL)
            .header("User-Agent", "XDropAndroid/$currentVersion")
            .header("Accept", "application/vnd.github+json")
            .get()
            .build()
        return apiClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return@use null
            parseReleaseJson(body)
        }
    }

    private fun fetchFromRedirect(currentVersion: String): ReleaseInfo? {
        val req = Request.Builder()
            .url(LATEST_PAGE_URL)
            .header("User-Agent", "XDropAndroid/$currentVersion")
            .head()
            .build()
        return noRedirectClient.newCall(req).execute().use { resp ->
            val location = resp.header("Location")?.trim().orEmpty()
            val tag = extractTagFromReleaseUrl(location) ?: return@use null
            val fullUrl = if (location.startsWith("http")) {
                location
            } else {
                "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag"
            }
            ReleaseInfo(
                tagName = tag,
                versionName = normalizeVersion(tag),
                htmlUrl = fullUrl
            )
        }
    }

    fun parseReleaseJson(rawJson: String): ReleaseInfo? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
            return null
        }
        val tagName = obj.optString("tag_name", "").trim()
        if (tagName.isBlank()) return null
        val htmlUrl = obj.optString("html_url", "").trim()
            .ifBlank { "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tagName" }
        val notes = obj.optString("body", "").trim()

        var apkUrl: String? = null
        var apkName: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                val dlUrl = a.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && dlUrl.isNotBlank()) {
                    apkName = name
                    apkUrl = dlUrl
                    break
                }
            }
        }

        return ReleaseInfo(
            tagName = tagName,
            versionName = normalizeVersion(tagName),
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkFileName = apkName,
            releaseNotes = notes
        )
    }

    fun extractTagFromReleaseUrl(url: String): String? {
        val marker = "/releases/tag/"
        val idx = url.indexOf(marker)
        if (idx == -1) return null
        val raw = url.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore('/')
            .trim()
        return raw.takeIf { it.isNotBlank() }
    }

    fun normalizeVersion(raw: String): String {
        return raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .trim()
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = parseVersionParts(remote)
        val cParts = parseVersionParts(current)
        if (rParts.isEmpty() || cParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = normalizeVersion(raw)
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isBlank()) return emptyList()
        return cleaned.split('.').mapNotNull { it.trim().toIntOrNull() }
    }
}
