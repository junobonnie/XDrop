package com.xdrop.downloader.core

import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.ParsedLink
import java.net.URI
import java.net.URLDecoder

object LinkParser {

    private val X_HOSTS = setOf(
        "x.com", "www.x.com", "mobile.x.com",
        "twitter.com", "www.twitter.com", "mobile.twitter.com",
        "fxtwitter.com", "www.fxtwitter.com",
        "vxtwitter.com", "www.vxtwitter.com",
        "fixupx.com", "www.fixupx.com",
        "fixvx.com", "www.fixvx.com",
        "twittpr.com", "www.twittpr.com",
        "girlcockx.com", "www.girlcockx.com",
        "nitter.net", "xcancel.com"
    )

    private val RESERVED_PATHS = setOf(
        "home", "explore", "notifications", "messages", "bookmarks",
        "lists", "topics", "communities", "settings", "compose", "intent",
        "search", "hashtag", "i", "tos", "privacy", "login", "signup",
        "account", "logout", "share", "who_to_follow", "jobs", "premium"
    )

    private val URL_REGEX = Regex(
        """https?://[^\s<>"'()\[\]{},]+""",
        RegexOption.IGNORE_CASE
    )

    private val BARE_X_REGEX = Regex(
        """(?<![/\w.@])(?:(?:(?:www|mobile)\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx|t\.co)(?:\.com)?|pbs\.twimg\.com|video\.twimg\.com)/[^\s<>"'()\[\]{},]+""",
        RegexOption.IGNORE_CASE
    )

    private val HANDLE_REGEX = Regex("""^@([A-Za-z0-9_]{1,15})$""")
    private val USERNAME_REGEX = Regex("""^[A-Za-z0-9_]{1,15}$""")
    private val STATUS_ID_REGEX = Regex("""^\d{5,25}$""")
    private val IMAGE_EXT_REGEX = Regex("""\.(jpe?g|png|webp|avif|bmp)$""", RegexOption.IGNORE_CASE)
    private val VIDEO_EXT_REGEX = Regex("""\.(mp4|m4v|webm|mov)$""", RegexOption.IGNORE_CASE)
    private val GIF_EXT_REGEX = Regex("""\.gif$""", RegexOption.IGNORE_CASE)
    private val PROFILE_SIZE_REGEX = Regex("""_(normal|bigger|mini|200x200|400x400)(?=\.[A-Za-z0-9]+$)""", RegexOption.IGNORE_CASE)

    private val SPLIT_HTTP_REGEX = Regex(
        """(?<=[^\s<>"'()\[\]{},=])(?=https?://)""",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT_AFTER_MEDIA_EXT_REGEX = Regex(
        """(?<=\.(?:jpe?g|png|webp|avif|bmp|gif|mp4|m4v|webm|mov))(?=(?:(?:www|mobile)\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx|t\.co|pbs\.twimg\.com|video\.twimg\.com))""",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT_AFTER_QUERY_PARAM_REGEX = Regex(
        """(?<=[?&]s=\d{1,3})(?=(?:(?:www|mobile)\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx|t\.co)(?:\.com)?/)""",
        RegexOption.IGNORE_CASE
    )

    internal fun splitConcatenatedLinks(rawText: String): String {
        return rawText
            .replace(SPLIT_HTTP_REGEX, "\n")
            .replace(SPLIT_AFTER_MEDIA_EXT_REGEX, "\n")
            .replace(SPLIT_AFTER_QUERY_PARAM_REGEX, "\n")
    }

    /**
     * Extracts and classifies all valid links (and bare @handles on their own tokens)
     * from arbitrary multi-line or concatenated pasted text. Deduplicates preserving order.
     */
    fun extractLinks(rawText: String): List<ParsedLink> {
        if (rawText.isBlank()) return emptyList()

        val separated = splitConcatenatedLinks(rawText)
        val matched = ArrayList<Pair<Int, ParsedLink>>()
        val fullUrlRanges = ArrayList<IntRange>()

        // 1. Full http/https URLs
        for (match in URL_REGEX.findAll(separated)) {
            val cleaned = trimTrailingPunctuation(match.value)
            val parsed = parseSingleUrl(cleaned)
            if (parsed.type != LinkType.UNKNOWN) {
                matched.add(match.range.first to parsed)
                fullUrlRanges.add(match.range)
            }
        }

        // 2. Bare x.com/... or twitter.com/... without scheme (skip overlaps inside full URLs)
        for (match in BARE_X_REGEX.findAll(separated)) {
            if (fullUrlRanges.any { match.range.first in it }) continue
            val raw = trimTrailingPunctuation(match.value)
            if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) continue
            val parsed = parseSingleUrl("https://$raw")
            if (parsed.type != LinkType.UNKNOWN) {
                matched.add(match.range.first to parsed)
            }
        }

        val found = LinkedHashMap<String, ParsedLink>()
        for ((_, parsed) in matched.sortedBy { it.first }) {
            found.putIfAbsent(parsed.normalized.lowercase(), parsed)
        }

        // 3. Standalone @username lines or comma/whitespace tokens (skip if email-like)
        separated.split(Regex("""[\s,;]+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { token ->
                val handleMatch = HANDLE_REGEX.matchEntire(token)
                if (handleMatch != null) {
                    val user = handleMatch.groupValues[1]
                    if (user.lowercase() !in RESERVED_PATHS) {
                        val norm = "https://x.com/$user/media"
                        found.putIfAbsent(
                            norm.lowercase(),
                            ParsedLink(
                                original = token,
                                normalized = norm,
                                type = LinkType.USER_MEDIA,
                                username = user
                            )
                        )
                    }
                }
            }

        return found.values.toList()
    }

    fun parseSingleUrl(rawUrl: String): ParsedLink {
        val trimmed = trimTrailingPunctuation(rawUrl.trim())
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return ParsedLink(trimmed, trimmed, LinkType.UNKNOWN)

        val host = (uri.host ?: return ParsedLink(trimmed, trimmed, LinkType.UNKNOWN)).lowercase()
        val path = uri.rawPath ?: ""
        val segments = path.split('/').filter { it.isNotBlank() }

        // t.co short link
        if (host == "t.co" && segments.isNotEmpty()) {
            return ParsedLink(
                original = trimmed,
                normalized = "https://t.co/${segments[0]}",
                type = LinkType.SHORT_LINK
            )
        }

        // Direct Twitter/X video & GIF CDN
        if (host == "video.twimg.com" || host.endsWith(".video.twimg.com")) {
            val isGif = path.contains("/tweet_video/", ignoreCase = true)
            return ParsedLink(
                original = trimmed,
                normalized = trimmed,
                type = if (isGif) LinkType.DIRECT_GIF else LinkType.DIRECT_VIDEO
            )
        }

        // Direct Twitter/X image / gif thumb CDN
        if (host == "pbs.twimg.com" || host.endsWith(".pbs.twimg.com")) {
            return when {
                path.contains("/tweet_video_thumb/", ignoreCase = true) -> {
                    ParsedLink(
                        original = trimmed,
                        normalized = upgradeTweetVideoThumbUrl(trimmed),
                        type = LinkType.DIRECT_GIF
                    )
                }
                path.contains("/media/", ignoreCase = true) -> {
                    ParsedLink(
                        original = trimmed,
                        normalized = upgradePbsMediaToOrig(trimmed),
                        type = LinkType.DIRECT_IMAGE
                    )
                }
                path.contains("/profile_images/", ignoreCase = true) -> {
                    ParsedLink(
                        original = trimmed,
                        normalized = upgradeProfileImageToOrig(trimmed),
                        type = LinkType.DIRECT_IMAGE
                    )
                }
                else -> {
                    ParsedLink(
                        original = trimmed,
                        normalized = trimmed,
                        type = LinkType.DIRECT_IMAGE
                    )
                }
            }
        }

        // X / Twitter / FxTwitter / VxTwitter posts and profiles
        if (host in X_HOSTS) {
            // /user/status/123456...
            val statusIdx = segments.indexOfFirst {
                it.equals("status", ignoreCase = true) || it.equals("statuses", ignoreCase = true)
            }
            if (statusIdx != -1 && statusIdx + 1 < segments.size) {
                val idPart = segments[statusIdx + 1]
                if (STATUS_ID_REGEX.matches(idPart)) {
                    val userCandidate = if (statusIdx >= 1) segments[statusIdx - 1] else null
                    val username = userCandidate?.takeIf {
                        !it.equals("web", true) && !it.equals("i", true) && USERNAME_REGEX.matches(it)
                    }
                    val norm = if (username != null) {
                        "https://x.com/$username/status/$idPart"
                    } else {
                        "https://x.com/i/status/$idPart"
                    }
                    return ParsedLink(
                        original = trimmed,
                        normalized = norm,
                        type = LinkType.POST,
                        username = username,
                        statusId = idPart
                    )
                }
            }

            // Profile URL: /username or /username/media (or /username/with_replies etc.)
            if (segments.isNotEmpty()) {
                val candidate = segments[0].removePrefix("@")
                if (USERNAME_REGEX.matches(candidate) && candidate.lowercase() !in RESERVED_PATHS) {
                    val sub = segments.getOrNull(1)?.lowercase()
                    val isProfileTab = sub == null || sub in setOf(
                        "media", "with_replies", "highlights", "articles", "likes", "photo", "video"
                    )
                    if (isProfileTab) {
                        return ParsedLink(
                            original = trimmed,
                            normalized = "https://x.com/$candidate/media",
                            type = LinkType.USER_MEDIA,
                            username = candidate
                        )
                    }
                }
            }
        }

        // Generic direct media URLs
        val lowerPath = path.lowercase()
        return when {
            GIF_EXT_REGEX.containsMatchIn(lowerPath) -> ParsedLink(trimmed, trimmed, LinkType.DIRECT_GIF)
            VIDEO_EXT_REGEX.containsMatchIn(lowerPath) -> ParsedLink(trimmed, trimmed, LinkType.DIRECT_VIDEO)
            IMAGE_EXT_REGEX.containsMatchIn(lowerPath) -> ParsedLink(trimmed, trimmed, LinkType.DIRECT_IMAGE)
            else -> ParsedLink(trimmed, trimmed, LinkType.UNKNOWN)
        }
    }

    /**
     * Rewrites any pbs.twimg.com/media/... URL to guaranteed highest quality (?format=X&name=orig).
     */
    fun upgradePbsMediaToOrig(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val rawPath = uri.rawPath ?: return url
        val queryMap = parseQuery(uri.rawQuery)

        // Strip trailing :large / :small / :orig / :medium from path
        val colonIdx = rawPath.indexOf(':')
        val cleanPath = if (colonIdx > rawPath.lastIndexOf('/')) {
            rawPath.substring(0, colonIdx)
        } else {
            rawPath
        }

        val lastSlash = cleanPath.lastIndexOf('/')
        val lastDot = cleanPath.lastIndexOf('.')
        val (basePath, extFromPath) = if (lastDot > lastSlash) {
            cleanPath.substring(0, lastDot) to cleanPath.substring(lastDot + 1).lowercase()
        } else {
            cleanPath to null
        }

        val format = (queryMap["format"] ?: extFromPath ?: "jpg").lowercase()
            .let { if (it == "jpeg") "jpg" else it }
        return "https://pbs.twimg.com$basePath?format=$format&name=orig"
    }

    fun upgradeProfileImageToOrig(url: String): String {
        return url.replace(PROFILE_SIZE_REGEX, "")
    }

    fun upgradeTweetVideoThumbUrl(url: String): String {
        val id = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBefore(':')
            .substringBefore('.')
        return if (id.isNotBlank()) "https://video.twimg.com/tweet_video/$id.mp4" else url
    }

    fun inferImageFormat(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val queryFormat = uri?.rawQuery?.let { parseQuery(it)["format"] }?.lowercase()
        if (!queryFormat.isNullOrBlank()) return if (queryFormat == "jpeg") "jpg" else queryFormat

        val path = uri?.rawPath ?: url
        val last = path.substringAfterLast('/').substringBefore(':')
        val ext = last.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "png", "webp", "gif", "avif", "bmp" -> ext
            "jpeg", "jpg" -> "jpg"
            else -> "jpg"
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null
            else {
                val k = runCatching { URLDecoder.decode(part.substring(0, idx), "UTF-8") }.getOrDefault(part.substring(0, idx))
                val v = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrDefault(part.substring(idx + 1))
                k.lowercase() to v
            }
        }.toMap()
    }

    private fun trimTrailingPunctuation(url: String): String {
        var result = url
        while (result.isNotEmpty() && result.last() in charArrayOf('.', ',', ';', '!', '?', ')', ']', '>', '"', '\'')) {
            result = result.dropLast(1)
        }
        return result
    }
}
