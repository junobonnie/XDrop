package com.xdrop.downloader.core

import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.MediaKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkParserTest {

    @Test
    fun extractsMultipleMixedLinksFromText() {
        val raw = """
            Check this post: https://x.com/NASA/status/2135829560469991617!
            And profile https://twitter.com/SpaceX/media, plus @ESA
            Direct img: https://pbs.twimg.com/media/HaP9qZOWsAAn0Pw.jpg?format=jpg&name=small
            Direct vid: https://video.twimg.com/amplify_video/123/vid/avc1/1920x1080/abc.mp4?tag=16
            Direct gif: https://video.twimg.com/tweet_video/HZSSEogXkAAPfP3.mp4
            Short: https://t.co/AbCdEf12
            Dup: https://twitter.com/NASA/status/2135829560469991617
        """.trimIndent()

        val links = LinkParser.extractLinks(raw)
        assertEquals(7, links.size)
        assertEquals(LinkType.POST, links[0].type)
        assertEquals("2135829560469991617", links[0].statusId)
        assertEquals(LinkType.USER_MEDIA, links[1].type)
        assertEquals("SpaceX", links[1].username)
        assertEquals(LinkType.DIRECT_IMAGE, links[2].type)
        assertTrue(links[2].normalized.contains("name=orig"))
        assertEquals(LinkType.DIRECT_VIDEO, links[3].type)
        assertEquals(LinkType.DIRECT_GIF, links[4].type)
        assertEquals(LinkType.SHORT_LINK, links[5].type)
        assertEquals(LinkType.USER_MEDIA, links[6].type)
        assertEquals("ESA", links[6].username)
    }

    @Test
    fun upgradesPbsLegacyColonLargeToOrig() {
        val upgraded = LinkParser.upgradePbsMediaToOrig("https://pbs.twimg.com/media/ABC123.png:large")
        assertEquals("https://pbs.twimg.com/media/ABC123?format=png&name=orig", upgraded)
    }

    @Test
    fun upgradesTweetVideoThumbToMp4() {
        val parsed = LinkParser.parseSingleUrl("https://pbs.twimg.com/tweet_video_thumb/HZSSEogXkAAPfP3.jpg")
        assertEquals(LinkType.DIRECT_GIF, parsed.type)
        assertEquals("https://video.twimg.com/tweet_video/HZSSEogXkAAPfP3.mp4", parsed.normalized)
    }

    @Test
    fun upgradesProfileImageToOriginal() {
        val orig = LinkParser.upgradeProfileImageToOrig(
            "https://pbs.twimg.com/profile_images/1321163587679784960/0ZxKlEKB_normal.jpg"
        )
        assertEquals("https://pbs.twimg.com/profile_images/1321163587679784960/0ZxKlEKB.jpg", orig)
    }

    @Test
    fun picksHighestBitrateMp4Variant() {
        val resolver = XMediaResolver()
        val mediaJson = JSONObject().apply {
            put(
                "formats",
                JSONArray()
                    .put(JSONObject().put("url", "https://video.twimg.com/a/pl/x.m3u8").put("container", "m3u8"))
                    .put(JSONObject().put("url", "https://video.twimg.com/a/vid/avc1/640x360/lo.mp4").put("container", "mp4").put("bitrate", 832000))
                    .put(JSONObject().put("url", "https://video.twimg.com/a/vid/avc1/1920x1080/hi.mp4").put("container", "mp4").put("bitrate", 10368000))
                    .put(JSONObject().put("url", "https://video.twimg.com/a/vid/avc1/1280x720/md.mp4").put("container", "mp4").put("bitrate", 2176000))
            )
        }
        val best = resolver.pickBestVideoFormat(mediaJson)!!
        assertEquals("https://video.twimg.com/a/vid/avc1/1920x1080/hi.mp4", best.url)
        assertEquals(1920, best.width)
        assertEquals(1080, best.height)
        assertEquals(10368000L, best.bitrate)
    }

    @Test
    fun ignoresReservedXRoutesAsUsers() {
        val parsed = LinkParser.parseSingleUrl("https://x.com/explore")
        assertEquals(LinkType.UNKNOWN, parsed.type)
    }

    @Test
    fun parsesMultiMediaStatusCorrectly() {
        val resolver = XMediaResolver()
        val status = JSONObject()
            .put("id", "99999")
            .put("author", JSONObject().put("screen_name", "NASA"))
            .put("url", "https://x.com/NASA/status/99999")
            .put(
                "media",
                JSONObject().put(
                    "all",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("type", "photo")
                                .put("id", "p1")
                                .put("url", "https://pbs.twimg.com/media/P1.jpg?name=large")
                                .put("width", 4000)
                                .put("height", 3000)
                        )
                        .put(
                            JSONObject()
                                .put("type", "gif")
                                .put("id", "g1")
                                .put("url", "https://video.twimg.com/tweet_video/G1.mp4")
                                .put("width", 480)
                                .put("height", 480)
                        )
                )
            )
        val items = resolver.parseStatusMedia(status, includeQuote = false)
        assertEquals(2, items.size)
        assertEquals(MediaKind.IMAGE, items[0].kind)
        assertTrue(items[0].url.contains("name=orig"))
        assertEquals(MediaKind.GIF, items[1].kind)
        assertEquals("https://video.twimg.com/tweet_video/G1.mp4", items[1].url)
    }

    @Test
    fun routesNonUserLinksToDownloadsAndUserLinksToXDrop() {
        // Non-user links (post, direct image, video, GIF) -> Download regardless of groupByUser
        assertEquals(
            "Download",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = false,
                isImage = true,
                username = "NASA",
                groupByUser = true
            )
        )
        assertEquals(
            "Download",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = false,
                isImage = false,
                username = "direct",
                groupByUser = false
            )
        )
        // User links -> Pictures/XDrop or Movies/XDrop (+ optional username folder)
        assertEquals(
            "Pictures/XDrop/NASA",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = true,
                username = "NASA",
                groupByUser = true
            )
        )
        assertEquals(
            "Movies/XDrop/NASA",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = false,
                username = "NASA",
                groupByUser = true
            )
        )
        assertEquals(
            "Pictures/XDrop",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = true,
                username = "NASA",
                groupByUser = false
            )
        )
    }

    @Test
    fun parsesAuthenticatedGraphQlTweetWithVisibilityResults() {
        val graphQlJson = """
            {
              "data": {
                "threaded_conversation_with_injections_v2": {
                  "instructions": [
                    {
                      "entries": [
                        {
                          "content": {
                            "itemContent": {
                              "tweet_results": {
                                "result": {
                                  "__typename": "TweetWithVisibilityResults",
                                  "tweet": {
                                    "__typename": "Tweet",
                                    "rest_id": "213999052383",
                                    "core": {
                                      "user_results": {
                                        "result": {
                                          "core": { "screen_name": "sample_user" }
                                        }
                                      }
                                    },
                                    "legacy": {
                                      "id_str": "213999052383",
                                      "full_text": "hello",
                                      "extended_entities": {
                                        "media": [
                                          {
                                            "id_str": "501",
                                            "type": "photo",
                                            "media_url_https": "https://pbs.twimg.com/media/ABCXYZ.jpg",
                                            "original_info": { "width": 2048, "height": 1536 }
                                          },
                                          {
                                            "id_str": "502",
                                            "type": "video",
                                            "media_url_https": "https://pbs.twimg.com/ext_tw_video_thumb/502.jpg",
                                            "original_info": { "width": 1920, "height": 1080 },
                                            "video_info": {
                                              "variants": [
                                                { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/a/pl/x.m3u8" },
                                                { "content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/a/vid/avc1/640x360/lo.mp4" },
                                                { "content_type": "video/mp4", "bitrate": 10368000, "url": "https://video.twimg.com/a/vid/avc1/1920x1080/hi.mp4" }
                                              ]
                                            }
                                          }
                                        ]
                                      }
                                    }
                                  }
                                }
                              }
                            }
                          }
                        }
                      ]
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val items = XGraphQlParser.extractPostMedia(graphQlJson, "213999052383", includeQuote = false)
        assertEquals(2, items.size)
        assertEquals(MediaKind.IMAGE, items[0].kind)
        assertEquals("sample_user", items[0].username)
        assertTrue(items[0].url.contains("name=orig"))
        assertEquals(MediaKind.VIDEO, items[1].kind)
        assertEquals("https://video.twimg.com/a/vid/avc1/1920x1080/hi.mp4", items[1].url)
        assertEquals(10368000L, items[1].bitrate)

        // Ensure unrelated target ID returns empty
        val miss = XGraphQlParser.extractPostMedia(graphQlJson, "111111111", includeQuote = false)
        assertTrue(miss.isEmpty())
    }

    @Test
    fun extractsCookieValuesSafely() {
        val header = "guest_id=v1%3A123; ct0=abcdef123456; auth_token=tok_xyz789; lang=ko"
        assertEquals("tok_xyz789", XAuthManager.extractCookieValue(header, "auth_token"))
        assertEquals("abcdef123456", XAuthManager.extractCookieValue(header, "ct0"))
        assertEquals("", XAuthManager.extractCookieValue(header, "missing"))
    }

    @Test
    fun cleansWebViewUserAgentKeepingChromeVersion() {
        val raw = "Mozilla/5.0 (Linux; Android 15; SampleDevice Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/142.0.7444.48 Mobile Safari/537.36"
        val cleaned = WebViewMediaFetcher.resolveRealUserAgent(raw)
        assertTrue(!cleaned.contains("; wv"))
        assertTrue(!cleaned.contains("Version/4.0"))
        assertTrue(cleaned.contains("Chrome/142.0.7444.48"))
    }

    @Test
    fun extractsLinksFromHtmlClipboardItem() {
        val html = """<a href="https://x.com/NASA/status/12345?s=20&amp;t=abc">Post</a>"""
        assertEquals(
            "https://x.com/NASA/status/12345?s=20&t=abc",
            ClipboardHelper.extractTextFromHtml(html)
        )
        assertEquals(
            "hello world",
            ClipboardHelper.extractTextFromHtml("<span>hello&nbsp;world</span>")
        )
    }

    @Test
    fun acceptedMimeTypesDoNotStartWithWildcard() {
        assertTrue(com.xdrop.downloader.ui.PasteFriendlyEditText.ACCEPTED_MIME_TYPES.isNotEmpty())
        assertTrue(
            com.xdrop.downloader.ui.PasteFriendlyEditText.ACCEPTED_MIME_TYPES.none {
                it.startsWith("*/")
            }
        )
    }

    @Test
    fun extractsConcatenatedUrlsWithoutDelimiters() {
        val glued =
            "https://x.com/sample_one/status/1000000000000000001?EC=sampleParam1&s=20" +
                "https://x.com/sample_two/status/1000000000000000002?LW=sampleParam2&s=20" +
                "https://x.com/sample_three/status/1000000000000000003?EC=sampleParam3&s=20" +
                "https://pbs.twimg.com/media/ABC123.jpg?name=small" +
                "https://video.twimg.com/tweet_video/GIF999.mp4" +
                "https://t.co/AbCd123" +
                "https://x.com/NASA/media" +
                "https://x.com/sample_one/status/1000000000000000001?s=20" // duplicate

        val links = LinkParser.extractLinks(glued)
        assertEquals(7, links.size)
        assertEquals("1000000000000000001", links[0].statusId)
        assertEquals("1000000000000000002", links[1].statusId)
        assertEquals("1000000000000000003", links[2].statusId)
        assertEquals(LinkType.DIRECT_IMAGE, links[3].type)
        assertTrue(links[3].normalized.contains("name=orig"))
        assertEquals(LinkType.DIRECT_GIF, links[4].type)
        assertEquals(LinkType.SHORT_LINK, links[5].type)
        assertEquals(LinkType.USER_MEDIA, links[6].type)
        assertEquals("NASA", links[6].username)
    }

    @Test
    fun extractsConcatenatedQueryThenBareDomain() {
        val glued = "https://x.com/a/status/123456?s=20x.com/b/status/789012" +
            "https://pbs.twimg.com/media/ONE.jpgpbs.twimg.com/media/TWO.png"
        val links = LinkParser.extractLinks(glued)
        assertEquals(4, links.size)
        assertEquals("123456", links[0].statusId)
        assertEquals("789012", links[1].statusId)
        assertEquals(LinkType.DIRECT_IMAGE, links[2].type)
        assertEquals(LinkType.DIRECT_IMAGE, links[3].type)
    }

    @Test
    fun encodesValidMultiFrameGif89a() {
        val w = 16
        val h = 16
        val baos = java.io.ByteArrayOutputStream()
        val encoder = GifEncoder(baos, w, h, loopCount = 0)

        val frame1 = IntArray(w * h) { i ->
            val r = (i % w) * 16
            val g = (i / w) * 16
            (0xFF shl 24) or (r shl 16) or (g shl 8) or 128
        }
        val frame2 = IntArray(w * h) { i ->
            val r = 255 - (i % w) * 16
            val g = (i / w) * 16
            (0xFF shl 24) or (r shl 16) or (g shl 8) or 64
        }

        encoder.addFrame(frame1, delayCs = 8, useDithering = true)
        encoder.addFrame(frame2, delayCs = 8, useDithering = true)
        encoder.finish()

        val bytes = baos.toByteArray()
        assertTrue(bytes.size > 64)
        val header = String(bytes, 0, 6, Charsets.US_ASCII)
        assertEquals("GIF89a", header)
        val ascii = String(bytes, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("NETSCAPE2.0"))
        assertEquals(0x3B.toByte(), bytes.last())
    }

    @Test
    fun filtersOtherAuthorsAndRepostsForStatusesFallback() {
        val resolver = XMediaResolver()
        val ownPost = JSONObject()
            .put("type", "status")
            .put("author", JSONObject().put("screen_name", "SampleCreator"))
        val otherAuthor = JSONObject()
            .put("type", "status")
            .put("author", JSONObject().put("screen_name", "someone_else"))
        val repostFlag = JSONObject()
            .put("type", "status")
            .put("repost", true)
            .put("author", JSONObject().put("screen_name", "samplecreator"))
        val repostType = JSONObject()
            .put("type", "repost")
            .put("author", JSONObject().put("screen_name", "samplecreator"))

        assertTrue(resolver.isAuthoredByUser(ownPost, "samplecreator"))
        assertTrue(!resolver.isAuthoredByUser(otherAuthor, "samplecreator"))
        assertTrue(!resolver.isAuthoredByUser(repostFlag, "samplecreator"))
        assertTrue(!resolver.isAuthoredByUser(repostType, "samplecreator"))
    }

    @Test
    fun computesCustomFolderPaths() {
        // Folder mode normalizes relative paths and adapts Pictures/Movies to avoid Scoped Storage errors
        assertEquals(
            "Pictures/좋아하는 짤",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = false,
                isImage = true,
                username = "NASA",
                groupByUser = true,
                saveTargetMode = com.xdrop.downloader.data.SaveTargetMode.FOLDER,
                customFolderPath = "Pictures/좋아하는 짤"
            )
        )
        assertEquals(
            "Download/MyX",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = false,
                isImage = true,
                username = "direct",
                groupByUser = false,
                saveTargetMode = com.xdrop.downloader.data.SaveTargetMode.FOLDER,
                customFolderPath = "MyX"
            )
        )
        assertEquals(
            "Movies/MySet/NASA",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = false,
                username = "NASA",
                groupByUser = true,
                saveTargetMode = com.xdrop.downloader.data.SaveTargetMode.FOLDER,
                customFolderPath = "Pictures/MySet"
            )
        )
        assertEquals(
            "DCIM/XDrop",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = false,
                isImage = false,
                username = "direct",
                groupByUser = false,
                saveTargetMode = com.xdrop.downloader.data.SaveTargetMode.FOLDER,
                customFolderPath = "DCIM/XDrop"
            )
        )
    }

    @Test
    fun computesUserTemplatePathsWithUserTag() {
        // Same DCIM/<@user> path for both photo and video -> identical folder
        assertEquals(
            "DCIM/sample_user",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = true,
                username = "sample_user",
                groupByUser = false,
                userPhotoFolderPath = "DCIM/<@user>",
                userVideoFolderPath = "DCIM/<@user>"
            )
        )
        assertEquals(
            "DCIM/sample_user",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = false,
                username = "sample_user",
                groupByUser = false,
                userPhotoFolderPath = "DCIM/<@user>",
                userVideoFolderPath = "DCIM/<@user>"
            )
        )
        // Same Download path with custom subfolder
        assertEquals(
            "Download/X/sample_user",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = false,
                username = "sample_user",
                groupByUser = true,
                userVideoFolderPath = "Download/X/<@user>"
            )
        )
        // Separate photo and video paths
        assertEquals(
            "Pictures/sample_user/img",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = true,
                username = "sample_user",
                groupByUser = true,
                userPhotoFolderPath = "Pictures/<@user>/img",
                userVideoFolderPath = "Movies/<@user>/vid"
            )
        )
        assertEquals(
            "Movies/sample_user/vid",
            MediaStoreSaver.computeRelativeFolder(
                isUserLink = true,
                isImage = false,
                username = "sample_user",
                groupByUser = true,
                userPhotoFolderPath = "Pictures/<@user>/img",
                userVideoFolderPath = "Movies/<@user>/vid"
            )
        )
        // Normalization preserves <@user> tag and maps Pictures -> Movies for videos
        assertEquals(
            "Movies/<@user>",
            MediaStoreSaver.normalizeUserTemplatePath("Pictures/<@user>", isImage = false)
        )
        assertEquals(
            "Download/MyX/<@user>",
            MediaStoreSaver.normalizeUserTemplatePath("MyX/<@USER>", isImage = true)
        )
    }

    @Test
    fun picksPlayableVideoVariantInCompatMode() {
        val v4k = com.xdrop.downloader.data.VideoVariantOption(
            url = "https://video.twimg.com/a/vid/avc1/2160x3840/4k.mp4?tag=29",
            bitrate = 25_128_000L,
            width = 2160,
            height = 3840,
            codec = "h264"
        )
        val v1080 = com.xdrop.downloader.data.VideoVariantOption(
            url = "https://video.twimg.com/a/vid/avc1/1080x1920/1080.mp4?tag=29",
            bitrate = 10_368_000L,
            width = 1080,
            height = 1920,
            codec = "h264"
        )
        val v720 = com.xdrop.downloader.data.VideoVariantOption(
            url = "https://video.twimg.com/a/vid/avc1/720x1280/720.mp4?tag=29",
            bitrate = 2_176_000L,
            width = 720,
            height = 1280,
            codec = "h264"
        )
        val item = com.xdrop.downloader.data.MediaItem(
            id = "v1",
            url = v4k.url,
            kind = MediaKind.VIDEO,
            fileName = "u_1.mp4",
            mimeType = "video/mp4",
            username = "u",
            sourceUrl = "https://x.com/u/status/1",
            width = 2160,
            height = 3840,
            bitrate = 25_128_000L,
            videoVariants = listOf(v4k, v1080, v720)
        )

        // Compat ON picks 1080p instead of 4K60 Level 5.2
        val compat = VideoCodecCompat.pickBestVariant(item, compatMode = true) { _, _ -> true }!!
        assertEquals(v1080.url, compat.url)

        // If hardware only supports up to 720p, falls back to 720p
        val compat720 = VideoCodecCompat.pickBestVariant(item, compatMode = true) { w, h ->
            maxOf(w, h) <= 1280
        }!!
        assertEquals(v720.url, compat720.url)

        // Compat OFF keeps full 4K
        val full = VideoCodecCompat.pickBestVariant(item, compatMode = false) { _, _ -> true }!!
        assertEquals(v4k.url, full.url)
    }

    @Test
    fun parsesAndComparesGitHubReleases() {
        assertTrue(UpdateChecker.isNewerVersion("v1.0.3", "1.0.2"))
        assertTrue(UpdateChecker.isNewerVersion("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isNewerVersion("2.0", "1.9.9"))
        assertEquals(false, UpdateChecker.isNewerVersion("v1.0.2", "1.0.2"))
        assertEquals(false, UpdateChecker.isNewerVersion("v1.0.1", "1.0.2"))
        assertEquals(false, UpdateChecker.isNewerVersion("v1.0.2-beta1", "1.0.2"))

        assertEquals(
            "v1.0.2",
            UpdateChecker.extractTagFromReleaseUrl("https://github.com/junobonnie/XDrop/releases/tag/v1.0.2")
        )
        assertEquals(
            null,
            UpdateChecker.extractTagFromReleaseUrl("https://github.com/junobonnie/XDrop/releases")
        )

        val json = """
            {
              "tag_name": "v1.0.3",
              "html_url": "https://github.com/junobonnie/XDrop/releases/tag/v1.0.3",
              "draft": false,
              "prerelease": false,
              "body": "Bug fixes",
              "assets": [
                {
                  "name": "notes.txt",
                  "browser_download_url": "https://example.com/notes.txt"
                },
                {
                  "name": "XDrop-v1.0.3.apk",
                  "browser_download_url": "https://github.com/junobonnie/XDrop/releases/download/v1.0.3/XDrop-v1.0.3.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = UpdateChecker.parseReleaseJson(json)!!
        assertEquals("v1.0.3", parsed.tagName)
        assertEquals("1.0.3", parsed.versionName)
        assertEquals("XDrop-v1.0.3.apk", parsed.apkFileName)
        assertEquals(
            "https://github.com/junobonnie/XDrop/releases/download/v1.0.3/XDrop-v1.0.3.apk",
            parsed.apkDownloadUrl
        )
        assertEquals("Bug fixes", parsed.releaseNotes)

        val draftJson = """{ "tag_name": "v9.9.9", "draft": true }"""
        assertEquals(null, UpdateChecker.parseReleaseJson(draftJson))
    }

    @Test
    fun resolvesSafSubSegmentsForSdCardAndNestedPaths() {
        assertEquals(
            "SD/XDrop/<@user>",
            MediaStoreSaver.normalizeSafTemplatePath("SD/XDrop/<@USER>")
        )
        assertEquals(
            "SD/a/b/<@user>/vid",
            MediaStoreSaver.normalizeSafTemplatePath("SD\\a\\b\\<@user>\\vid")
        )
        assertEquals(
            listOf("sample_user"),
            MediaStoreSaver.resolveSafSubSegments("SD/XDrop", "SD/XDrop/<@user>", "sample_user")
        )
        assertEquals(
            listOf("sample_user", "img"),
            MediaStoreSaver.resolveSafSubSegments("SD/XDrop", "SD/XDrop/<@user>/img", "sample_user")
        )
        assertEquals(
            emptyList<String>(),
            MediaStoreSaver.resolveSafSubSegments("SD/XDrop", "SD/XDrop", "sample_user")
        )
        assertEquals(
            listOf("MyMedia", "sample_user"),
            MediaStoreSaver.resolveSafSubSegments("SD", "SD/MyMedia/<@user>", "sample_user")
        )
        assertEquals(
            emptyList<String>(),
            MediaStoreSaver.resolveSafSubSegments("SD/XDrop", "SD/XDrop/<@user>", "")
        )
        assertEquals(
            emptyList<String>(),
            MediaStoreSaver.resolveSafSubSegments("SD/XDrop", "DCIM/<@user>", "sample_user")
        )
    }

    @Test
    fun computesUploadTimestampsInOrder() {
        val olderId = "2137000000000000000"
        val newerId = "2138000000000000000"
        val nowMs = 2_000_000_000_000L

        val olderMs = MediaStoreSaver.snowflakeTimestampMs(olderId)
        val newerMs = MediaStoreSaver.snowflakeTimestampMs(newerId)
        assertTrue(olderMs >= MediaStoreSaver.TWITTER_EPOCH_MS)
        assertTrue(newerMs > olderMs)

        // Multi-media attachments stay ordered 1 -> 2 -> 3 in newest-first Gallery view
        val first = MediaStoreSaver.computeMediaTimestampMs(0L, newerId, mediaIndex = 0, nowMs = nowMs)
        val second = MediaStoreSaver.computeMediaTimestampMs(0L, newerId, mediaIndex = 1, nowMs = nowMs)
        val third = MediaStoreSaver.computeMediaTimestampMs(0L, newerId, mediaIndex = 2, nowMs = nowMs)
        assertTrue(first > second && second > third)
        assertEquals(1000L, first - second)

        // Explicit unix timestamp overrides Snowflake ID
        val explicit = MediaStoreSaver.computeMediaTimestampMs(1_700_000_000L, newerId, mediaIndex = 1, nowMs = nowMs)
        assertEquals(1_699_999_999_000L, explicit)

        // Invalid / direct ID returns 0L
        assertEquals(0L, MediaStoreSaver.computeMediaTimestampMs(0L, "direct_123", mediaIndex = 0, nowMs = nowMs))
    }

    @Test
    fun sortsAllPostsAndMediaInUploadOrder() {
        fun item(
            id: String,
            statusId: String?,
            fileName: String,
            kind: MediaKind,
            uploadedAtMs: Long
        ) = com.xdrop.downloader.data.MediaItem(
            id = id,
            url = "https://pbs.twimg.com/media/$fileName",
            kind = kind,
            fileName = fileName,
            mimeType = if (kind == MediaKind.VIDEO) "video/mp4" else "image/jpeg",
            username = "sample_user",
            statusId = statusId,
            sourceUrl = "https://x.com/sample_user",
            uploadedAtMs = uploadedAtMs
        )

        val newerPhotos = listOf(
            item("p2_1", "200", "u_200_1.jpg", MediaKind.IMAGE, 2000L),
            item("p2_2", "200", "u_200_2.jpg", MediaKind.IMAGE, 1999L),
            item("p2_3", "200", "u_200_3.jpg", MediaKind.IMAGE, 1998L),
            item("p2_4", "200", "u_200_4.jpg", MediaKind.IMAGE, 1997L)
        )
        val olderMixed = listOf(
            item("p1_1", "100", "u_100_1.mp4", MediaKind.VIDEO, 1000L),
            item("p1_2", "100", "u_100_2.jpg", MediaKind.IMAGE, 999L)
        )
        val direct = listOf(
            item("d1", null, "direct_1.jpg", MediaKind.IMAGE, 0L)
        )

        val sorted = DownloadEngine.sortForOrderedSave(newerPhotos + olderMixed + direct)
        // Saved oldest-first and last-attachment-first so newest-first views read:
        // p2_1, p2_2, p2_3, p2_4, p1_1, p1_2
        assertEquals(
            listOf("p1_2", "p1_1", "p2_4", "p2_3", "p2_2", "p2_1", "d1"),
            sorted.map { it.id }
        )
    }

    @Test
    fun parsesMinimalAvcMp4AndConvertsToAnnexB() {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val sz = payload.size + 8
            out.write(byteArrayOf((sz ushr 24).toByte(), (sz ushr 16).toByte(), (sz ushr 8).toByte(), sz.toByte()))
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            out.write(payload)
            return out.toByteArray()
        }
        fun u32(v: Int): ByteArray = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun u16(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun concat(vararg parts: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for (p in parts) out.write(p)
            return out.toByteArray()
        }

        val sps = byteArrayOf(0x67, 0x4D, 0x40, 0x15)
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xE5.toByte(), 0x2C)
        val avcc = box("avcC", concat(byteArrayOf(1, 0x4D, 0x40, 0x15, 0xFF.toByte(), 0xE1.toByte()), u16(sps.size), sps, byteArrayOf(1), u16(pps.size), pps))
        val avc1Body = ByteArray(78)
        avc1Body[24] = (600 ushr 8).toByte(); avc1Body[25] = (600 and 0xFF).toByte()
        avc1Body[26] = (248 ushr 8).toByte(); avc1Body[27] = (248 and 0xFF).toByte()
        val avc1 = box("avc1", concat(avc1Body, avcc))
        val stsd = box("stsd", concat(u32(0), u32(1), avc1))
        val stts = box("stts", concat(u32(0), u32(1), u32(1), u32(5)))
        val ctts = box("ctts", concat(u32(0), u32(1), u32(1), u32(10)))
        val stsc = box("stsc", concat(u32(0), u32(1), u32(1), u32(1), u32(1)))
        val samplePayload = concat(u32(4), byteArrayOf(0x65, 1, 2, 3))
        val stsz = box("stsz", concat(u32(0), u32(0), u32(1), u32(samplePayload.size)))
        val ftyp = box("ftyp", "iso5\u0000\u0000\u0002\u0000iso6mp41".toByteArray(Charsets.ISO_8859_1))

        val tkhdPayload = ByteArray(84)
        tkhdPayload[76] = (600 ushr 8).toByte(); tkhdPayload[77] = (600 and 0xFF).toByte()
        tkhdPayload[80] = (248 ushr 8).toByte(); tkhdPayload[81] = (248 and 0xFF).toByte()
        val tkhd = box("tkhd", tkhdPayload)
        val mdhd = box("mdhd", concat(u32(0), u32(0), u32(0), u32(100), u32(190)))
        val hdlr = box("hdlr", concat(ByteArray(8), "vide".toByteArray(Charsets.ISO_8859_1), ByteArray(12)))

        // First pass with dummy stco to compute mdat payload offset
        fun buildMp4(mdatPayloadOffset: Int): ByteArray {
            val stco = box("stco", concat(u32(0), u32(1), u32(mdatPayloadOffset)))
            val stbl = box("stbl", concat(stsd, stts, ctts, stsc, stsz, stco))
            val minf = box("minf", stbl)
            val mdia = box("mdia", concat(mdhd, hdlr, minf))
            val trak = box("trak", concat(tkhd, mdia))
            val moov = box("moov", trak)
            val mdat = box("mdat", samplePayload)
            return concat(ftyp, moov, mdat)
        }
        val probe = buildMp4(0)
        val mp4 = buildMp4(probe.size - samplePayload.size)

        val parsed = SimpleMp4Demuxer.parseBytes(mp4)!!
        assertEquals(600, parsed.width)
        assertEquals(248, parsed.height)
        assertEquals(1_900_000L, parsed.durationUs)
        assertEquals(4, parsed.naluLengthSize)
        assertEquals(1, parsed.samples.size)
        assertEquals(100_000L, parsed.samples[0].ptsUs)

        val annexB = SimpleMp4Demuxer.avccSampleToAnnexB(
            mp4,
            parsed.samples[0].offset.toInt(),
            parsed.samples[0].size,
            parsed.naluLengthSize
        )
        assertEquals(8, annexB.size)
        assertEquals(0.toByte(), annexB[0])
        assertEquals(0.toByte(), annexB[1])
        assertEquals(0.toByte(), annexB[2])
        assertEquals(1.toByte(), annexB[3])
        assertEquals(0x65.toByte(), annexB[4])
    }
}
