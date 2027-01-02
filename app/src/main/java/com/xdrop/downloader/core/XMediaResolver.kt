package com.xdrop.downloader.core

import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.data.ParsedLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class XMediaResolver(
    val httpClient: OkHttpClient = defaultClient()
) {
    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun resolveShortLink(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        noRedirectClient.newCall(req).execute().use { resp ->
            resp.request.url.toString()
        }
    }

    suspend fun resolvePost(
        statusId: String,
        authorHint: String? = null,
        includeQuote: Boolean = false
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val endpoints = buildList {
            add("https://api.fxtwitter.com/2/status/$statusId")
            val user = authorHint?.takeIf { it.isNotBlank() } ?: "i"
            add("https://api.fxtwitter.com/$user/status/$statusId")
        }

        var lastError: Exception? = null
        for (endpoint in endpoints) {
            try {
                val json = fetchJsonWithRetry(endpoint, maxRetries = 2)
                val statusObj = json.optJSONObject("status") ?: json.optJSONObject("tweet")
                if (statusObj != null) {
                    return@withContext parseStatusMedia(statusObj, includeQuote)
                }
                val code = json.optInt("code", 200)
                if (code == 404) throw IOException("게시물을 찾을 수 없습니다 (삭제되었거나 비공개).")
                if (code == 401 || code == 403) throw IOException("비공개 또는 접근이 제한된 게시물입니다.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("게시물 정보를 가져오지 못했습니다.")
    }

    /**
     * Streams user's media tab page by page via api.fxtwitter.com/2/profile/{user}/media.
     * Calls [onPage] immediately for each fetched page so downloads begin right away.
     */
    suspend fun resolveUserMediaStream(
        screenName: String,
        maxPosts: Int,
        includeQuote: Boolean,
        onStatus: (String) -> Unit,
        onPage: suspend (List<MediaItem>, postsScanned: Int, estimatedTotal: Int?) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        var estimatedTotal: Int? = null
        runCatching {
            val profile = fetchJsonWithRetry(
                "https://api.fxtwitter.com/2/profile/${encodePath(screenName)}",
                maxRetries = 2
            )
            val user = profile.optJSONObject("user")
            if (user != null) {
                if (user.optBoolean("protected", false)) {
                    throw IOException("@$screenName 계정은 비공개 계정이라 미디어를 가져올 수 없습니다.")
                }
                val mc = user.optInt("media_count", -1)
                if (mc >= 0) estimatedTotal = mc
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            if (err.message?.contains("비공개") == true) throw err
        }

        var useStatusesFallback = false
        var cursor: String? = null
        val seenStatusIds = HashSet<String>()
        val seenCursors = HashSet<String>()
        var postsScanned = 0
        var emptyStreak = 0
        var pageIndex = 0
        var totalMediaFound = 0

        while (true) {
            if (maxPosts > 0 && postsScanned >= maxPosts) break

            val endpointSuffix = if (useStatusesFallback) "statuses" else "media"
            val url = buildString {
                append("https://api.fxtwitter.com/2/profile/")
                append(encodePath(screenName))
                append("/")
                append(endpointSuffix)
                if (!cursor.isNullOrBlank()) {
                    append("?cursor=")
                    append(URLEncoder.encode(cursor, "UTF-8"))
                }
            }

            pageIndex++
            onStatus(
                buildString {
                    append("@$screenName ")
                    append(if (useStatusesFallback) "게시물에서 미디어 스캔 중" else "미디어 스캔 중")
                    append(" (페이지 $pageIndex")
                    if (estimatedTotal != null && estimatedTotal!! > 0) {
                        append(" · 약 ${estimatedTotal}개 게시물")
                    }
                    append(")")
                }
            )

            val json = try {
                fetchJsonWithRetry(url, maxRetries = 4)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // Some public accounts (e.g. certain NSFW/media-heavy profiles) return 404 on
                // /profile/{user} and /profile/{user}/media while /profile/{user}/statuses works.
                if (!useStatusesFallback && pageIndex == 1 && isNotFoundOrRestricted(e)) {
                    useStatusesFallback = true
                    cursor = null
                    seenCursors.clear()
                    pageIndex = 0
                    emptyStreak = 0
                    continue
                }
                throw e
            }

            val code = json.optInt("code", 200)
            if (code == 404 || code == 401 || code == 403) {
                if (!useStatusesFallback && pageIndex == 1) {
                    useStatusesFallback = true
                    cursor = null
                    seenCursors.clear()
                    pageIndex = 0
                    emptyStreak = 0
                    continue
                }
                if (code == 404) throw IOException("@$screenName 유저를 찾을 수 없습니다.")
                throw IOException("@$screenName 계정에 접근할 수 없습니다.")
            }

            val results = json.optJSONArray("results") ?: JSONArray()
            val pageMedia = ArrayList<MediaItem>()
            var newStatusesInPage = 0

            for (i in 0 until results.length()) {
                if (maxPosts > 0 && postsScanned >= maxPosts) break
                val statusObj = results.optJSONObject(i) ?: continue
                val sid = statusObj.optString("id", "")
                if (sid.isNotBlank() && !seenStatusIds.add(sid)) continue

                newStatusesInPage++

                if (useStatusesFallback && !isAuthoredByUser(statusObj, screenName)) {
                    continue
                }

                val extracted = parseStatusMedia(statusObj, includeQuote)
                if (useStatusesFallback) {
                    if (extracted.isNotEmpty()) {
                        postsScanned++
                        pageMedia.addAll(extracted)
                    }
                } else {
                    postsScanned++
                    pageMedia.addAll(extracted)
                }
            }

            if (pageMedia.isNotEmpty()) {
                totalMediaFound += pageMedia.size
                onPage(pageMedia, postsScanned, estimatedTotal)
            }

            val nextCursor = json.optJSONObject("cursor")
                ?.optString("bottom")
                ?.takeIf { it.isNotBlank() }

            // If /media returned an empty first page, also try /statuses fallback once
            if (!useStatusesFallback && pageIndex == 1 && results.length() == 0 && totalMediaFound == 0) {
                useStatusesFallback = true
                cursor = null
                seenCursors.clear()
                pageIndex = 0
                emptyStreak = 0
                continue
            }

            if (results.length() == 0 || newStatusesInPage == 0) {
                emptyStreak++
                if (emptyStreak >= 2 || nextCursor == null) break
            } else {
                emptyStreak = 0
            }

            if (nextCursor == null || !seenCursors.add(nextCursor)) break
            cursor = nextCursor

            // Gentle delay to avoid hitting API rate limits on large user profiles
            delay(300L)
        }

        postsScanned
    }

    internal fun isAuthoredByUser(statusObj: JSONObject, targetScreenName: String): Boolean {
        val type = statusObj.optString("type", "").lowercase()
        if (type == "repost" || statusObj.optBoolean("repost", false)) return false
        val authorScreenName = statusObj.optJSONObject("author")
            ?.optString("screen_name", "")
            .orEmpty()
        return authorScreenName.isNotBlank() &&
            authorScreenName.equals(targetScreenName, ignoreCase = true)
    }

    private fun isNotFoundOrRestricted(e: IOException): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("404") ||
            msg.contains("401") ||
            msg.contains("403") ||
            msg.contains("찾을 수 없습니다") ||
            msg.contains("접근이 제한")
    }

    fun resolveDirect(parsed: ParsedLink): List<MediaItem> {
        val url = parsed.normalized
        val safeHash = (url.hashCode().toUInt()).toString(16)
        return when (parsed.type) {
            LinkType.DIRECT_IMAGE -> {
                val ext = LinkParser.inferImageFormat(url)
                val baseId = extractCleanId(url, "img_$safeHash")
                val mime = when (ext) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    "avif" -> "image/avif"
                    "bmp" -> "image/bmp"
                    else -> "image/jpeg"
                }
                listOf(
                    MediaItem(
                        id = "direct_img_$safeHash",
                        url = url,
                        kind = MediaKind.IMAGE,
                        fileName = "x_${baseId}.$ext",
                        mimeType = mime,
                        username = "direct",
                        sourceUrl = parsed.original,
                        thumbnailUrl = url
                    )
                )
            }
            LinkType.DIRECT_VIDEO -> {
                val baseId = extractCleanId(url, "vid_$safeHash")
                listOf(
                    MediaItem(
                        id = "direct_vid_$safeHash",
                        url = url,
                        kind = MediaKind.VIDEO,
                        fileName = "x_${baseId}.mp4",
                        mimeType = "video/mp4",
                        username = "direct",
                        sourceUrl = parsed.original
                    )
                )
            }
            LinkType.DIRECT_GIF -> {
                val isMp4 = url.contains(".mp4", ignoreCase = true) ||
                    url.contains("tweet_video/", ignoreCase = true)
                val ext = if (isMp4) "mp4" else "gif"
                val mime = if (isMp4) "video/mp4" else "image/gif"
                val fallback = if (parsed.original != url && parsed.original.contains("tweet_video_thumb")) {
                    parsed.original
                } else {
                    null
                }
                val baseId = extractCleanId(url, "gif_$safeHash")
                listOf(
                    MediaItem(
                        id = "direct_gif_$safeHash",
                        url = url,
                        fallbackUrl = fallback,
                        kind = MediaKind.GIF,
                        fileName = "x_gif_${baseId}.$ext",
                        mimeType = mime,
                        username = "direct",
                        sourceUrl = parsed.original,
                        thumbnailUrl = fallback ?: if (!isMp4) url else null
                    )
                )
            }
            else -> emptyList()
        }
    }

    internal fun parseStatusMedia(statusObj: JSONObject, includeQuote: Boolean): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        out.addAll(extractFromSingleStatus(statusObj))

        if (includeQuote) {
            val quote = statusObj.optJSONObject("quote")
            if (quote != null) {
                out.addAll(extractFromSingleStatus(quote))
            }
        }
        return out
    }

    private fun extractFromSingleStatus(statusObj: JSONObject): List<MediaItem> {
        val statusId = statusObj.optString("id", "post")
        val author = statusObj.optJSONObject("author")
        val username = sanitizeSegment(
            author?.optString("screen_name")?.takeIf { it.isNotBlank() } ?: "x"
        )
        val sourceUrl = statusObj.optString("url")
            .takeIf { it.isNotBlank() }
            ?: "https://x.com/$username/status/$statusId"
        val caption = statusObj.optString("text", "").take(120)
        val createdSec = statusObj.optLong("created_timestamp", 0L)

        val mediaObj = statusObj.optJSONObject("media") ?: return emptyList()
        val all = mediaObj.optJSONArray("all") ?: run {
            val merged = JSONArray()
            mediaObj.optJSONArray("photos")?.let { for (i in 0 until it.length()) merged.put(it.get(i)) }
            mediaObj.optJSONArray("videos")?.let { for (i in 0 until it.length()) merged.put(it.get(i)) }
            merged
        }

        val items = ArrayList<MediaItem>()
        for (i in 0 until all.length()) {
            val m = all.optJSONObject(i) ?: continue
            val type = m.optString("type", "").lowercase()
            val mediaId = m.optString("id", "${statusId}_${i + 1}")
            val indexSuffix = i + 1
            val uploadedAtMs = MediaStoreSaver.computeMediaTimestampMs(createdSec, statusId, i)

            when (type) {
                "photo", "image" -> {
                    val rawUrl = m.optString("url", "")
                    if (rawUrl.isBlank()) continue
                    val origUrl = if (rawUrl.contains("pbs.twimg.com/media/", ignoreCase = true)) {
                        LinkParser.upgradePbsMediaToOrig(rawUrl)
                    } else {
                        rawUrl
                    }
                    val ext = LinkParser.inferImageFormat(origUrl)
                    val mime = when (ext) {
                        "png" -> "image/png"
                        "webp" -> "image/webp"
                        "avif" -> "image/avif"
                        else -> "image/jpeg"
                    }
                    items.add(
                        MediaItem(
                            id = "${statusId}_${mediaId}_photo",
                            url = origUrl,
                            kind = MediaKind.IMAGE,
                            fileName = "${username}_${statusId}_${indexSuffix}.$ext",
                            mimeType = mime,
                            username = username,
                            statusId = statusId,
                            sourceUrl = sourceUrl,
                            width = m.optInt("width", 0),
                            height = m.optInt("height", 0),
                            thumbnailUrl = origUrl,
                            caption = caption,
                            uploadedAtMs = uploadedAtMs
                        )
                    )
                }

                "video" -> {
                    val variants = extractVideoVariants(m)
                    val best = variants.firstOrNull() ?: continue
                    items.add(
                        MediaItem(
                            id = "${statusId}_${mediaId}_video",
                            url = best.url,
                            fallbackUrl = m.optString("url").takeIf { it.isNotBlank() && it != best.url },
                            kind = MediaKind.VIDEO,
                            fileName = "${username}_${statusId}_${indexSuffix}.mp4",
                            mimeType = "video/mp4",
                            username = username,
                            statusId = statusId,
                            sourceUrl = sourceUrl,
                            width = if (best.width > 0) best.width else m.optInt("width", 0),
                            height = if (best.height > 0) best.height else m.optInt("height", 0),
                            bitrate = best.bitrate,
                            thumbnailUrl = m.optString("thumbnail_url").ifBlank { null },
                            caption = caption,
                            videoVariants = variants.map {
                                com.xdrop.downloader.data.VideoVariantOption(
                                    url = it.url,
                                    bitrate = it.bitrate,
                                    width = it.width,
                                    height = it.height,
                                    codec = it.codec
                                )
                            },
                            uploadedAtMs = uploadedAtMs
                        )
                    )
                }

                "gif" -> {
                    val best = pickBestVideoFormat(m)
                    val gifUrl = best?.url ?: m.optString("url", "")
                    if (gifUrl.isBlank()) continue
                    items.add(
                        MediaItem(
                            id = "${statusId}_${mediaId}_gif",
                            url = gifUrl,
                            kind = MediaKind.GIF,
                            fileName = "${username}_${statusId}_${indexSuffix}_gif.mp4",
                            mimeType = "video/mp4",
                            username = username,
                            statusId = statusId,
                            sourceUrl = sourceUrl,
                            width = m.optInt("width", 0),
                            height = m.optInt("height", 0),
                            thumbnailUrl = m.optString("thumbnail_url").ifBlank { null },
                            caption = caption,
                            uploadedAtMs = uploadedAtMs
                        )
                    )
                }
            }
        }
        return items
    }

    internal data class VideoVariant(
        val url: String,
        val bitrate: Long,
        val width: Int,
        val height: Int,
        val codec: String = ""
    )

    internal fun extractVideoVariants(mediaObj: JSONObject): List<VideoVariant> {
        val formats = mediaObj.optJSONArray("formats") ?: mediaObj.optJSONArray("variants")
        val candidates = ArrayList<VideoVariant>()

        if (formats != null) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val url = f.optString("url", "")
                if (url.isBlank()) continue
                val container = f.optString("container", "").lowercase()
                val contentType = f.optString("content_type", "").lowercase()
                val isMp4 = container == "mp4" ||
                    contentType.contains("mp4") ||
                    url.contains(".mp4", ignoreCase = true)
                if (!isMp4) continue

                val bitrate = f.optLong("bitrate", 0L)
                val (w, h) = parseDimensionsFromUrl(url)
                val rawCodec = f.optString("codec", "").lowercase()
                val codec = rawCodec.ifBlank {
                    when {
                        url.contains("/avc1/", ignoreCase = true) -> "h264"
                        url.contains("/hvc1/", ignoreCase = true) || url.contains("/hev1/", ignoreCase = true) -> "hevc"
                        url.contains("/av01/", ignoreCase = true) -> "av1"
                        url.contains("/vp09/", ignoreCase = true) -> "vp9"
                        else -> ""
                    }
                }
                candidates.add(VideoVariant(url, bitrate, w, h, codec))
            }
        }

        if (candidates.isNotEmpty()) {
            return candidates
                .distinctBy { it.url }
                .sortedWith(
                    compareByDescending<VideoVariant> { it.bitrate }
                        .thenByDescending { it.width.toLong() * it.height.toLong() }
                )
        }

        val fallbackUrl = mediaObj.optString("url", "")
        if (fallbackUrl.isBlank()) return emptyList()
        val (w, h) = parseDimensionsFromUrl(fallbackUrl)
        return listOf(VideoVariant(fallbackUrl, 0L, w, h))
    }

    internal fun pickBestVideoFormat(mediaObj: JSONObject): VideoVariant? {
        return extractVideoVariants(mediaObj).firstOrNull()
    }

    private fun parseDimensionsFromUrl(url: String): Pair<Int, Int> {
        val match = RES_REGEX.find(url) ?: return 0 to 0
        val w = match.groupValues[1].toIntOrNull() ?: 0
        val h = match.groupValues[2].toIntOrNull() ?: 0
        return w to h
    }

    private suspend fun fetchJsonWithRetry(url: String, maxRetries: Int): JSONObject {
        var attempt = 0
        var lastException: Exception? = null
        while (attempt <= maxRetries) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 429 || resp.code in 500..599) {
                        val backoff = (1500L shl attempt).coerceAtMost(12_000L)
                        lastException = IOException("서버 응답 지연 (HTTP ${resp.code})")
                        if (attempt < maxRetries) {
                            delay(backoff)
                            attempt++
                            return@use
                        }
                        throw lastException!!
                    }
                    if (!resp.isSuccessful) {
                        if (resp.code == 404) throw IOException("대상을 찾을 수 없습니다 (HTTP 404).")
                        if (resp.code == 401 || resp.code == 403) throw IOException("접근이 제한된 콘텐츠입니다 (HTTP ${resp.code}).")
                        throw IOException("API 요청 실패 (HTTP ${resp.code})")
                    }
                    if (body.isBlank()) throw IOException("빈 응답을 받았습니다.")
                    return JSONObject(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (e.message?.contains("404") == true ||
                    e.message?.contains("접근이 제한") == true ||
                    e.message?.contains("비공개") == true
                ) {
                    throw e
                }
                if (attempt >= maxRetries) throw e
                delay((1000L shl attempt).coerceAtMost(8_000L))
            } catch (e: Exception) {
                lastException = e
                if (attempt >= maxRetries) throw e
                delay(1000L)
            }
            attempt++
        }
        throw lastException ?: IOException("요청에 실패했습니다.")
    }

    private fun extractCleanId(url: String, fallback: String): String {
        val last = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBefore(':')
            .substringBeforeLast('.')
        val cleaned = sanitizeSegment(last)
        return cleaned.ifBlank { fallback }
    }

    private fun encodePath(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun sanitizeSegment(raw: String): String {
        return raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('_', '.')
            .take(64)
            .ifBlank { "x" }
    }

    companion object {
        const val USER_AGENT =
            "XDropAndroid/1.0 (+https://x.com)"
        private val RES_REGEX = Regex("""/(\d{2,5})x(\d{2,5})/""")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
