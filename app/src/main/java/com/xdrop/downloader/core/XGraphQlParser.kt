package com.xdrop.downloader.core

import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.MediaKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin parser for X's authenticated GraphQL JSON responses
 * (TweetResultByRestId, TweetDetail, UserMedia, UserTweets).
 */
object XGraphQlParser {

    /**
     * Finds the exact target tweet matching [targetStatusId] anywhere inside the
     * GraphQL response tree (ignoring unrelated replies) and extracts all media.
     */
    fun extractPostMedia(
        rawJson: String,
        targetStatusId: String,
        includeQuote: Boolean
    ): List<MediaItem> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val tweetObj = findTweetById(root, targetStatusId) ?: return emptyList()
        return extractMediaFromTweet(tweetObj, includeQuote)
    }

    /**
     * Extracts all media tweets authored by [targetScreenName] from a UserMedia / UserTweets
     * GraphQL response.
     */
    fun extractUserMedia(
        rawJson: String,
        targetScreenName: String,
        includeQuote: Boolean
    ): List<MediaItem> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val collected = ArrayList<JSONObject>()
        collectTweets(root, collected)

        val seenIds = HashSet<String>()
        val items = ArrayList<MediaItem>()
        for (rawTweet in collected) {
            val tweet = unwrapTweet(rawTweet) ?: continue
            val id = tweetId(tweet)
            if (id.isBlank() || !seenIds.add(id)) continue
            val author = extractScreenName(tweet)
            if (targetScreenName.isNotBlank() &&
                !author.equals(targetScreenName, ignoreCase = true)
            ) {
                continue
            }
            items.addAll(extractMediaFromTweet(tweet, includeQuote))
        }
        return items
    }

    internal fun findTweetById(node: Any?, targetId: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                val unwrapped = unwrapTweet(node)
                if (unwrapped != null && tweetId(unwrapped) == targetId && unwrapped.has("legacy")) {
                    return unwrapped
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val found = findTweetById(node.opt(key), targetId)
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findTweetById(node.opt(i), targetId)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun collectTweets(node: Any?, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                val unwrapped = unwrapTweet(node)
                if (unwrapped != null && tweetId(unwrapped).isNotBlank() && unwrapped.has("legacy")) {
                    out.add(unwrapped)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    // Avoid descending into reply/quoted nested tweets unintentionally unless parsed by caller
                    if (key == "quoted_status_result" || key == "retweeted_status_result") continue
                    collectTweets(node.opt(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectTweets(node.opt(i), out)
                }
            }
        }
    }

    private fun unwrapTweet(obj: JSONObject): JSONObject? {
        val type = obj.optString("__typename", "")
        if (type == "TweetWithVisibilityResults") {
            return obj.optJSONObject("tweet")?.let { unwrapTweet(it) ?: it }
        }
        if (type == "Tweet" || (obj.has("rest_id") && obj.has("legacy"))) {
            return obj
        }
        return null
    }

    private fun tweetId(tweet: JSONObject): String {
        val rest = tweet.optString("rest_id", "")
        if (rest.isNotBlank()) return rest
        return tweet.optJSONObject("legacy")?.optString("id_str", "").orEmpty()
    }

    private fun extractScreenName(tweet: JSONObject): String {
        val userResult = tweet.optJSONObject("core")
            ?.optJSONObject("user_results")
            ?.optJSONObject("result")
        val fromCore = userResult?.optJSONObject("core")?.optString("screen_name", "")
        if (!fromCore.isNullOrBlank()) return fromCore
        val fromLegacy = userResult?.optJSONObject("legacy")?.optString("screen_name", "")
        if (!fromLegacy.isNullOrBlank()) return fromLegacy
        return "x"
    }

    internal fun extractMediaFromTweet(tweet: JSONObject, includeQuote: Boolean): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        out.addAll(extractFromSingleTweet(tweet))

        if (includeQuote) {
            val quoteResult = tweet.optJSONObject("quoted_status_result")?.optJSONObject("result")
            val quoteTweet = quoteResult?.let { unwrapTweet(it) ?: it }
            if (quoteTweet != null && quoteTweet.has("legacy")) {
                out.addAll(extractFromSingleTweet(quoteTweet))
            }
        }
        return out
    }

    private fun extractFromSingleTweet(tweet: JSONObject): List<MediaItem> {
        val statusId = tweetId(tweet).ifBlank { "post" }
        val username = sanitize(extractScreenName(tweet))
        val legacy = tweet.optJSONObject("legacy") ?: return emptyList()
        val mediaArray = legacy.optJSONObject("extended_entities")?.optJSONArray("media")
            ?: legacy.optJSONObject("entities")?.optJSONArray("media")
            ?: return emptyList()

        val sourceUrl = "https://x.com/$username/status/$statusId"
        val caption = legacy.optString("full_text", "").take(120)
        val items = ArrayList<MediaItem>()

        for (i in 0 until mediaArray.length()) {
            val m = mediaArray.optJSONObject(i) ?: continue
            val type = m.optString("type", "").lowercase()
            val mediaId = m.optString("id_str", "${statusId}_${i + 1}")
            val indexSuffix = i + 1
            val uploadedAtMs = MediaStoreSaver.computeMediaTimestampMs(0L, statusId, i)
            val origInfo = m.optJSONObject("original_info")
            val origW = origInfo?.optInt("width", 0) ?: 0
            val origH = origInfo?.optInt("height", 0) ?: 0

            when (type) {
                "photo" -> {
                    val rawUrl = m.optString("media_url_https", "")
                        .ifBlank { m.optString("media_url", "") }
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
                            width = origW,
                            height = origH,
                            thumbnailUrl = origUrl,
                            caption = caption,
                            uploadedAtMs = uploadedAtMs
                        )
                    )
                }

                "video" -> {
                    val variants = extractMp4Variants(m.optJSONObject("video_info"))
                    val best = variants.firstOrNull() ?: continue
                    items.add(
                        MediaItem(
                            id = "${statusId}_${mediaId}_video",
                            url = best.url,
                            kind = MediaKind.VIDEO,
                            fileName = "${username}_${statusId}_${indexSuffix}.mp4",
                            mimeType = "video/mp4",
                            username = username,
                            statusId = statusId,
                            sourceUrl = sourceUrl,
                            width = if (best.width > 0) best.width else origW,
                            height = if (best.height > 0) best.height else origH,
                            bitrate = best.bitrate,
                            thumbnailUrl = m.optString("media_url_https").ifBlank { null },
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

                "animated_gif" -> {
                    val best = extractMp4Variants(m.optJSONObject("video_info")).firstOrNull() ?: continue
                    items.add(
                        MediaItem(
                            id = "${statusId}_${mediaId}_gif",
                            url = best.url,
                            kind = MediaKind.GIF,
                            fileName = "${username}_${statusId}_${indexSuffix}_gif.mp4",
                            mimeType = "video/mp4",
                            username = username,
                            statusId = statusId,
                            sourceUrl = sourceUrl,
                            width = origW,
                            height = origH,
                            thumbnailUrl = m.optString("media_url_https").ifBlank { null },
                            caption = caption,
                            uploadedAtMs = uploadedAtMs
                        )
                    )
                }
            }
        }
        return items
    }

    private data class Variant(
        val url: String,
        val bitrate: Long,
        val width: Int,
        val height: Int,
        val codec: String = ""
    )

    private fun extractMp4Variants(videoInfo: JSONObject?): List<Variant> {
        val variants = videoInfo?.optJSONArray("variants") ?: return emptyList()
        val candidates = ArrayList<Variant>()
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val ct = v.optString("content_type", "").lowercase()
            val url = v.optString("url", "")
            if (url.isBlank()) continue
            if (ct != "video/mp4" && !url.contains(".mp4", ignoreCase = true)) continue
            val bitrate = v.optLong("bitrate", 0L)
            val m = RES_REGEX.find(url)
            val w = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val h = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val codec = when {
                url.contains("/avc1/", ignoreCase = true) -> "h264"
                url.contains("/hvc1/", ignoreCase = true) || url.contains("/hev1/", ignoreCase = true) -> "hevc"
                url.contains("/av01/", ignoreCase = true) -> "av1"
                url.contains("/vp09/", ignoreCase = true) -> "vp9"
                else -> ""
            }
            candidates.add(Variant(url, bitrate, w, h, codec))
        }
        return candidates
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<Variant> { it.bitrate }
                    .thenByDescending { it.width.toLong() * it.height.toLong() }
            )
    }

    private fun sanitize(raw: String): String {
        return raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('_', '.')
            .take(64)
            .ifBlank { "x" }
    }

    private val RES_REGEX = Regex("""/(\d{2,5})x(\d{2,5})/""")
}
