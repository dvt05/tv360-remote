package com.tv360.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class YouTubeResolverTest {

    @Test
    fun directVideoUrlsAndMobileShareTextResolveWithoutNetworkCalls() {
        val fetchCount = AtomicInteger(0)
        val resolver = YouTubeResolver {
            fetchCount.incrementAndGet()
            error("httpFetch must not be called for direct video URLs")
        }

        val cases = listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ" to "dQw4w9WgXcQ",
            "https://www.youtube.com/watch?app=desktop&v=dQw4w9WgXcQ&t=42s" to "dQw4w9WgXcQ",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ" to "dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=abc" to "dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=xyz" to "dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/abc12345678?feature=share" to "abc12345678",
            "https://www.youtube.com/live/LIVE1234567?si=share" to "LIVE1234567",
            "https://www.youtube.com/embed/dQw4w9WgXcQ" to "dQw4w9WgXcQ",
            "Xem clip hay https://youtu.be/dQw4w9WgXcQ?si=1" to "dQw4w9WgXcQ",
            "Clip mới (https://www.youtube.com/shorts/abc12345678) hay quá!" to "abc12345678",
            "youtu.be/dQw4w9WgXcQ?si=99" to "dQw4w9WgXcQ",
            "youtu.be/dQw4w9WgXcQ?si=99 hay quá" to "dQw4w9WgXcQ"
        )

        for ((input, expectedId) in cases) {
            assertEquals("extractVideoIdFromUrl($input)", expectedId, YouTubeResolver.extractVideoIdFromUrl(input))

            val res = resolver.resolve(input, mode = "autoplay", fallbackTitle = "Clip Hay")
            assertTrue("Expected success for $input, got ${res.exceptionOrNull()}", res.isSuccess)
            val resolved = res.getOrThrow()
            assertEquals("https://www.youtube.com/watch?v=$expectedId", resolved.launchUrl)
            assertEquals("Clip Hay", resolved.title)
            assertTrue("Expected directPlayback=true for $input", resolved.directPlayback)
        }

        assertEquals(0, fetchCount.get())
    }

    @Test
    fun playlistUrlsReturnNormalizedUrlWithoutNetworkCalls() {
        val fetchCount = AtomicInteger(0)
        val resolver = YouTubeResolver {
            fetchCount.incrementAndGet()
            error("httpFetch must not be called for playlists")
        }

        val res = resolver.resolve(
            "https://www.youtube.com/playlist?list=PL12345",
            fallbackTitle = "Bolero Tuyển Chọn"
        )
        assertTrue(res.isSuccess)
        val resolved = res.getOrThrow()
        assertEquals("https://www.youtube.com/playlist?list=PL12345", resolved.launchUrl)
        assertEquals("Bolero Tuyển Chọn", resolved.title)
        assertFalse(resolved.directPlayback)

        val mobileShare = resolver.resolve("Nghe list https://m.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sg&si=1!")
        assertTrue(mobileShare.isSuccess)
        assertEquals("https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sg", mobileShare.getOrThrow().launchUrl)

        assertEquals(0, fetchCount.get())
    }

    @Test
    fun liveChannelResolvesCanonicalWatchUrlAndStripsYouTubeSuffixWhenOnline() {
        val fetchedUrls = mutableListOf<String>()
        val liveHtml = """
            <!doctype html>
            <html>
            <head>
              <title>VTV24 Trực tiếp - YouTube</title>
              <link rel="canonical" href="https://www.youtube.com/watch?v=LIVE1234567">
            </head>
            <body></body>
            </html>
        """.trimIndent()

        val resolver = YouTubeResolver { url ->
            fetchedUrls += url
            liveHtml
        }

        for (input in listOf("@vtv24/live", "https://www.youtube.com/@vtv24/live", "@vtv24")) {
            val res = resolver.resolve(input, mode = "autoplay", fallbackTitle = "VTV24")
            assertTrue("Expected success for $input", res.isSuccess)
            val resolved = res.getOrThrow()
            assertEquals("https://www.youtube.com/watch?v=LIVE1234567", resolved.launchUrl)
            assertEquals("VTV24 Trực tiếp", resolved.title)
            assertTrue(resolved.directPlayback)
        }

        assertEquals(
            listOf(
                "https://www.youtube.com/@vtv24/live",
                "https://www.youtube.com/@vtv24/live",
                "https://www.youtube.com/@vtv24/live"
            ),
            fetchedUrls
        )

        // Also support reversed attribute order on <link href=... rel="canonical">
        val reversedHtml = """
            <html><head>
            <link href='https://m.youtube.com/watch?v=LIVE7654321&amp;feature=live' rel='canonical'/>
            <title>HTV9 &amp; Tin tức - YouTube</title>
            </head></html>
        """.trimIndent()
        val parsed = YouTubeResolver.extractLiveVideoFromHtml(reversedHtml)
        assertNotNull(parsed)
        assertEquals("LIVE7654321", parsed?.first)
        assertEquals("HTV9 & Tin tức", parsed?.second)

        // Generic "YouTube" / "- YouTube" title yields null so resolve() uses fallbackTitle
        val genericTitleHtml = """
            <html><head>
            <link rel="canonical" href="https://www.youtube.com/watch?v=LIVE0000001">
            <title>YouTube</title>
            </head></html>
        """.trimIndent()
        val genericRes = YouTubeResolver { genericTitleHtml }
            .resolve("@vtv24/live", fallbackTitle = "VTV24 Fallback")
            .getOrThrow()
        assertEquals("https://www.youtube.com/watch?v=LIVE0000001", genericRes.launchUrl)
        assertEquals("VTV24 Fallback", genericRes.title)
        assertTrue(genericRes.directPlayback)
    }

    @Test
    fun liveChannelFallsBackSafelyWhenOfflineNullOrException() {
        // Offline HTML has channel canonical URL (no watch?v=), even if unrelated videoId exists in page JSON
        val offlineHtml = """
            <html>
            <head>
              <title>VTV24 - YouTube</title>
              <link rel="canonical" href="https://www.youtube.com/channel/UCabsd1234">
            </head>
            <body>{"videoRenderer":{"videoId":"OLDVIDEO123"}}</body>
            </html>
        """.trimIndent()

        assertNull(YouTubeResolver.extractLiveVideoFromHtml(offlineHtml))

        val offlineResolver = YouTubeResolver { offlineHtml }
        val offlineRes = offlineResolver.resolve("@vtv24/live", mode = "autoplay", fallbackTitle = "VTV24 Trực tiếp")
        assertTrue(offlineRes.isSuccess)
        assertEquals("https://www.youtube.com/@vtv24/live", offlineRes.getOrThrow().launchUrl)
        assertEquals("VTV24 Trực tiếp", offlineRes.getOrThrow().title)
        assertFalse(offlineRes.getOrThrow().directPlayback)

        val nullResolver = YouTubeResolver { null }
        val nullRes = nullResolver.resolve("https://www.youtube.com/@vtv24/live", fallbackTitle = "VTV24")
        assertTrue(nullRes.isSuccess)
        assertEquals("https://www.youtube.com/@vtv24/live", nullRes.getOrThrow().launchUrl)
        assertFalse(nullRes.getOrThrow().directPlayback)

        val throwingResolver = YouTubeResolver { throw IOException("network down") }
        val throwRes = throwingResolver.resolve("@vtv24/live")
        assertTrue(throwRes.isSuccess)
        assertEquals("https://www.youtube.com/@vtv24/live", throwRes.getOrThrow().launchUrl)
        assertFalse(throwRes.getOrThrow().directPlayback)

        // /channel/<id>/live fallback also preserves canonical channel URL
        val channelFallback = nullResolver.resolve(
            "https://www.youtube.com/channel/UC12345678/live",
            fallbackTitle = "Kênh Trực Tiếp"
        )
        assertTrue(channelFallback.isSuccess)
        assertEquals("https://www.youtube.com/channel/UC12345678/live", channelFallback.getOrThrow().launchUrl)
        assertFalse(channelFallback.getOrThrow().directPlayback)

        // Browse mode should skip network fetch and return channel URL directly
        val browseFetchCount = AtomicInteger(0)
        val browseResolver = YouTubeResolver {
            browseFetchCount.incrementAndGet()
            null
        }
        val browseRes = browseResolver.resolve("@vtv24/live", mode = "browse")
        assertTrue(browseRes.isSuccess)
        assertEquals("https://www.youtube.com/@vtv24/live", browseRes.getOrThrow().launchUrl)
        assertFalse(browseRes.getOrThrow().directPlayback)
        assertEquals(0, browseFetchCount.get())
    }

    @Test
    fun vietnameseSearchAutoplayBrowseAndFetchFailure() {
        val keyword = "nhạc bolero & trữ tình 100%"
        val expectedSearchUrl =
            "https://www.youtube.com/results?search_query=nh%E1%BA%A1c+bolero+%26+tr%E1%BB%AF+t%C3%ACnh+100%25"

        val requestedUrls = mutableListOf<String>()
        val searchHtml = """
            <script>var ytInitialData = {"contents":{"videoRenderer":{"videoId":"BOLERO12345","title":{"runs":[{"text":"Nhạc Bolero Xưa"}]}}}};</script>
        """.trimIndent()

        val autoplayResolver = YouTubeResolver { url ->
            requestedUrls += url
            searchHtml
        }
        val autoplayRes = autoplayResolver.resolve(keyword, mode = "autoplay")
        assertTrue(autoplayRes.isSuccess)
        val resolvedAutoplay = autoplayRes.getOrThrow()
        assertEquals(listOf(expectedSearchUrl), requestedUrls)
        assertEquals("https://www.youtube.com/watch?v=BOLERO12345", resolvedAutoplay.launchUrl)
        assertEquals("Nhạc Bolero Xưa", resolvedAutoplay.title)
        assertTrue(resolvedAutoplay.directPlayback)

        // Realistic ytInitialData layout with thumbnail & badges between videoId and title
        val realisticHtml = """
            {"videoRenderer":{"videoId":"BOLERO99999","thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/vi/BOLERO99999/hq720.jpg"}]},"title":{"runs":[{"text":"Tuyển tập Bolero \u0026quot;Trữ Tình\u0026quot;"}]}}}
        """.trimIndent()
        val parsed = YouTubeResolver.extractFirstSearchVideoFromHtml(realisticHtml)
        assertNotNull(parsed)
        assertEquals("BOLERO99999", parsed?.first)
        assertEquals("Tuyển tập Bolero \"Trữ Tình\"", parsed?.second)

        // mode = "browse" returns encoded search URL without calling httpFetch
        val browseFetchCount = AtomicInteger(0)
        val browseResolver = YouTubeResolver {
            browseFetchCount.incrementAndGet()
            searchHtml
        }
        val browseRes = browseResolver.resolve(keyword, mode = "browse", fallbackTitle = "Bolero")
        assertTrue(browseRes.isSuccess)
        assertEquals(expectedSearchUrl, browseRes.getOrThrow().launchUrl)
        assertEquals("Bolero", browseRes.getOrThrow().title)
        assertFalse(browseRes.getOrThrow().directPlayback)
        assertEquals(0, browseFetchCount.get())

        // Fetch error / null / missing videoRenderer falls back safely to encoded search URL
        val failResolver = YouTubeResolver { null }
        val failRes = failResolver.resolve(keyword, mode = "autoplay")
        assertTrue(failRes.isSuccess)
        assertEquals(expectedSearchUrl, failRes.getOrThrow().launchUrl)
        assertFalse(failRes.getOrThrow().directPlayback)

        val emptyHtmlResolver = YouTubeResolver { "<html><body>no results</body></html>" }
        val emptyHtmlRes = emptyHtmlResolver.resolve(keyword, mode = "autoplay")
        assertTrue(emptyHtmlRes.isSuccess)
        assertEquals(expectedSearchUrl, emptyHtmlRes.getOrThrow().launchUrl)
        assertFalse(emptyHtmlRes.getOrThrow().directPlayback)

        // Passing a /results?search_query=... URL also works in both autoplay and browse modes
        val resultsUrlRes = autoplayResolver.resolve(expectedSearchUrl, mode = "autoplay")
        assertTrue(resultsUrlRes.isSuccess)
        assertEquals("https://www.youtube.com/watch?v=BOLERO12345", resultsUrlRes.getOrThrow().launchUrl)
        assertTrue(resultsUrlRes.getOrThrow().directPlayback)
    }

    @Test
    fun plainVietnameseQueriesWithColonsAreAllowedAsSearch() {
        val resolver = YouTubeResolver { null }
        val res = resolver.resolve("VTV1: Thời sự 19:00 hôm nay", mode = "browse")
        assertTrue("Colon in Vietnamese query must not be treated as unsafe scheme", res.isSuccess)
        assertTrue(res.getOrThrow().launchUrl.startsWith("https://www.youtube.com/results?search_query="))
        assertFalse(res.getOrThrow().directPlayback)
    }

    @Test
    fun blocksUnsafeSchemesAndNonYouTubeHosts() {
        val fetchCount = AtomicInteger(0)
        val resolver = YouTubeResolver {
            fetchCount.incrementAndGet()
            null
        }

        val unsafeInputs = listOf(
            "",
            "   ",
            "javascript:alert(1)",
            "JAVASCRIPT:alert(document.cookie)",
            "Xem ngay javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.android.contacts/contacts",
            "intent://www.youtube.com/#Intent;scheme=https;end",
            "data:text/html,<script>alert(1)</script>",
            "http://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "http://youtu.be/dQw4w9WgXcQ",
            "https://evil.example/watch?v=12345678901",
            "https://notyoutube.com/watch?v=12345678901",
            "https://youtube.com.evil.com/watch?v=12345678901",
            "https://youtube.com@evil.com/watch?v=12345678901",
            "https://evil.com/?q=https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/"
        )

        for (bad in unsafeInputs) {
            val res = resolver.resolve(bad)
            assertTrue("Expected Result.failure for unsafe input '$bad'", res.isFailure)
            if (bad != "https://www.youtube.com/") {
                assertNull("extractVideoIdFromUrl must reject '$bad'", YouTubeResolver.extractVideoIdFromUrl(bad))
            }
        }

        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("http://youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("javascript:alert(1)"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("file:///etc/passwd"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("content://media/1"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("intent://youtube.com/#Intent;end"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("data:text/plain,hi"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("https://evil.example/watch?v=12345678901"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("https://notyoutube.com/watch?v=12345678901"))
        assertFalse(YouTubeResolver.isAllowedYouTubeUrl("https://youtube.com@evil.com/watch?v=12345678901"))

        assertTrue(YouTubeResolver.isAllowedYouTubeUrl("https://youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(YouTubeResolver.isAllowedYouTubeUrl("https://www.youtube.com/@vtv24/live"))
        assertTrue(YouTubeResolver.isAllowedYouTubeUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(YouTubeResolver.isAllowedYouTubeUrl("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(YouTubeResolver.isAllowedYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"))

        assertEquals(0, fetchCount.get())
    }

    @Test
    fun decodesHtmlAndJsonEscapesWithoutDoubleUnescapingAndCapsHtmlReadAt512Kb() {
        val htmlLive = """
            <html><head>
              <link rel="canonical" href="https://www.youtube.com/watch?v=ESC12345678">
              <title>Nhạc &amp; Đời &#39;99&#39; &quot;HD&quot; &lt;Live&gt; \u0026amp; - YouTube</title>
            </head></html>
        """.trimIndent()
        val livePair = YouTubeResolver.extractLiveVideoFromHtml(htmlLive)
        assertNotNull(livePair)
        assertEquals("ESC12345678", livePair?.first)
        assertEquals("Nhạc & Đời '99' \"HD\" <Live> &", livePair?.second)

        val htmlSearch = """
            {"videoRenderer":{"videoId":"JSON1234567","title":{"runs":[{"text":"Phim \"Đất Rừng\" \u0026 Nhạc \/ 100% &amp;quot;"}]}}}
        """.trimIndent()
        val searchPair = YouTubeResolver.extractFirstSearchVideoFromHtml(htmlSearch)
        assertNotNull(searchPair)
        assertEquals("JSON1234567", searchPair?.first)
        assertEquals("Phim \"Đất Rừng\" & Nhạc / 100% &quot;", searchPair?.second)

        // Verify 512 KB HTML read limit protects low-RAM TV boxes
        val oversized = ByteArray(600 * 1024) { 'a'.code.toByte() }
        val bounded = YouTubeResolver.readBoundedUtf8(ByteArrayInputStream(oversized))
        assertEquals(512 * 1024, bounded.length)

        // Verify default constructor offline safety for direct URLs and blocked hosts
        val defaultResolver = YouTubeResolver()
        val directDefault = defaultResolver.resolve("https://youtu.be/dQw4w9WgXcQ")
        assertTrue(directDefault.isSuccess)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", directDefault.getOrThrow().launchUrl)
        assertNull(YouTubeResolver.defaultOkHttpFetch("https://evil.example/watch?v=12345678901"))
        assertNull(YouTubeResolver.defaultOkHttpFetch("http://www.youtube.com/watch?v=12345678901"))
    }
}
