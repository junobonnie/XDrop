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
}
