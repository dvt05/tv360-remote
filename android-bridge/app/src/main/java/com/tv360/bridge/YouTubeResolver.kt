package com.tv360.bridge

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ResolvedYouTube(
    val launchUrl: String,
    val title: String,
    val directPlayback: Boolean
)

/**
 * Phân giải đầu vào YouTube ngay trên Android TV Box:
 * - Link video / share text / playlist: chuẩn hóa an toàn (không gọi mạng).
 * - Link kênh livestream (`@handle/live`): lấy canonical `watch?v=...` khi đang live, fallback an toàn khi offline/lỗi mạng.
 * - Từ khóa tìm kiếm tiếng Việt: ở chế độ `autoplay`, trích kết quả đầu tiên để phát thẳng video; fallback về trang tìm kiếm khi cần.
 */
class YouTubeResolver(
    private val httpFetch: (url: String) -> String? = defaultOkHttpFetch
) {

    fun resolve(
        input: String,
        mode: String = "autoplay",
        fallbackTitle: String = ""
    ): Result<ResolvedYouTube> {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Vui lòng nhập link YouTube hoặc từ khóa tìm kiếm"))
        }
        if (containsUnsafeScheme(trimmed)) {
            return Result.failure(IllegalArgumentException("URL không hợp lệ hoặc không được phép"))
        }

        val cleanMode = mode.trim().lowercase(Locale.US)
        val cleanFallback = fallbackTitle.trim()

        val candidateUrl = extractCandidateUrl(trimmed)
        if (candidateUrl != null) {
            if (!isAllowedYouTubeUrl(candidateUrl)) {
                return Result.failure(IllegalArgumentException("Chỉ hỗ trợ liên kết https:// từ YouTube"))
            }
            val uri = parseUriOrNull(candidateUrl)
                ?: return Result.failure(IllegalArgumentException("URL YouTube không hợp lệ"))

            extractVideoIdFromNormalizedUri(uri)?.let { videoId ->
                return Result.success(
                    ResolvedYouTube(
                        launchUrl = "https://www.youtube.com/watch?v=$videoId",
                        title = cleanFallback.ifEmpty { "YouTube Video" },
                        directPlayback = true
                    )
                )
            }

            extractPlaylistIdFromNormalizedUri(uri)?.let { listId ->
                return Result.success(
                    ResolvedYouTube(
                        launchUrl = "https://www.youtube.com/playlist?list=$listId",
                        title = cleanFallback.ifEmpty { "Danh sách phát YouTube" },
                        directPlayback = false
                    )
                )
            }

            extractChannelTargetFromNormalizedUri(uri)?.let { channel ->
                return Result.success(resolveChannel(channel, cleanMode, cleanFallback))
            }

            extractSearchQueryFromNormalizedUri(uri)?.let { query ->
                return Result.success(resolveSearch(query, cleanMode, cleanFallback))
            }

            return Result.failure(IllegalArgumentException("Link YouTube không được hỗ trợ hoặc thiếu ID"))
        }

        val handleMatch = BARE_HANDLE_REGEX.matchEntire(trimmed)
        if (handleMatch != null) {
            val handle = handleMatch.groupValues[1]
            val hasLiveSuffix = handleMatch.groupValues[2].isNotEmpty()
            val channel = ChannelTarget(
                canonicalUrl = "https://www.youtube.com/$handle${if (hasLiveSuffix) "/live" else ""}",
                liveFetchUrl = "https://www.youtube.com/$handle/live",
                label = handle
            )
            return Result.success(resolveChannel(channel, cleanMode, cleanFallback))
        }

        return Result.success(resolveSearch(trimmed, cleanMode, cleanFallback))
    }

    private fun resolveChannel(
        channel: ChannelTarget,
        cleanMode: String,
        cleanFallback: String
    ): ResolvedYouTube {
        val defaultTitle = cleanFallback.ifEmpty { channel.label }
        if (cleanMode != "browse") {
            val html = safeFetch(channel.liveFetchUrl)
            if (html != null) {
                val live = extractLiveVideoFromHtml(html)
                if (live != null) {
                    val resolvedTitle = live.second?.takeIf { it.isNotBlank() } ?: defaultTitle
                    return ResolvedYouTube(
                        launchUrl = "https://www.youtube.com/watch?v=${live.first}",
                        title = resolvedTitle,
                        directPlayback = true
                    )
                }
            }
        }
        return ResolvedYouTube(
            launchUrl = channel.canonicalUrl,
            title = defaultTitle,
            directPlayback = false
        )
    }

    private fun resolveSearch(
        query: String,
        cleanMode: String,
        cleanFallback: String
    ): ResolvedYouTube {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://www.youtube.com/results?search_query=$encodedQuery"
        val defaultTitle = cleanFallback.ifEmpty { query }
        if (cleanMode != "browse") {
            val html = safeFetch(searchUrl)
            if (html != null) {
                val first = extractFirstSearchVideoFromHtml(html)
                if (first != null) {
                    val resolvedTitle = first.second?.takeIf { it.isNotBlank() } ?: defaultTitle
                    return ResolvedYouTube(
                        launchUrl = "https://www.youtube.com/watch?v=${first.first}",
                        title = resolvedTitle,
                        directPlayback = true
                    )
                }
            }
        }
        return ResolvedYouTube(
            launchUrl = searchUrl,
            title = defaultTitle,
            directPlayback = false
        )
    }

    private fun safeFetch(url: String): String? = try {
        httpFetch(url)
    } catch (_: Throwable) {
        null
    }

    private data class ChannelTarget(
        val canonicalUrl: String,
        val liveFetchUrl: String,
        val label: String
    )

    companion object {
        private const val HTTP_TIMEOUT_SECONDS = 6L
        internal const val MAX_HTML_BYTES = 512 * 1024
        private const val ACCEPT_LANGUAGE = "vi-VN,vi;q=0.9"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val ALLOWED_YOUTUBE_HOSTS = setOf(
            "youtube.com",
            "www.youtube.com",
            "m.youtube.com",
            "music.youtube.com",
            "youtu.be"
        )

        private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,32}$")
        private val PLAYLIST_ID_REGEX = Regex("^[A-Za-z0-9_-]{2,128}$")

        private val UNSAFE_START_SCHEME_REGEX = Regex(
            "^(?:javascript|data|vbscript|file|intent|content|about|blob|ftp|mailto|tel|sms):",
            RegexOption.IGNORE_CASE
        )
        private val UNSAFE_EMBEDDED_SCHEME_REGEX = Regex(
            "\\b(?:javascript|data|vbscript|file|intent|content|about|blob|ftp):[^\\s]+",
            RegexOption.IGNORE_CASE
        )
        private val SCHEME_URL_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'<>()\]]+)""")
        private val SCHEMELESS_YT_REGEX = Regex(
            """^((?:www\.|m\.|music\.)?(?:youtube\.com|youtu\.be)/[^\s"'<>()\]]+)""",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_URL_PUNCT_REGEX = Regex("""[.,!?;:)\]]+$""")

        private val DIRECT_PATH_VIDEO_REGEX = Regex("""^/(?:live|shorts|embed)/([A-Za-z0-9_-]{6,32})(?:/|$)""")
        private val BARE_HANDLE_REGEX = Regex("""^(@[A-Za-z0-9_.-]{2,64})(/live)?/?$""", RegexOption.IGNORE_CASE)
        private val HANDLE_PATH_REGEX = Regex("""^/(@[A-Za-z0-9_.-]{2,64})(/live)?/?$""", RegexOption.IGNORE_CASE)
        private val CHANNEL_ID_PATH_REGEX = Regex("""^/channel/([A-Za-z0-9_-]{4,64})(/live)?/?$""", RegexOption.IGNORE_CASE)
        private val LEGACY_CHANNEL_PATH_REGEX = Regex("""^/(c|user)/([A-Za-z0-9_.-]{2,64})(/live)?/?$""", RegexOption.IGNORE_CASE)

        private val LINK_TAG_REGEX = Regex("""<link\b([^>]*)>""", RegexOption.IGNORE_CASE)
        private val META_TAG_REGEX = Regex("""<meta\b([^>]*)>""", RegexOption.IGNORE_CASE)
        private val REL_CANONICAL_REGEX = Regex("""\brel\s*=\s*(?:["']canonical["']|canonical\b)""", RegexOption.IGNORE_CASE)
        private val OG_URL_PROP_REGEX = Regex("""\bproperty\s*=\s*(?:["']og:url["']|og:url\b)""", RegexOption.IGNORE_CASE)
        private val HREF_ATTR_REGEX = Regex("""\bhref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val CONTENT_ATTR_REGEX = Regex("""\bcontent\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val HTML_TITLE_REGEX = Regex("""<title\b[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val TRAILING_YOUTUBE_SUFFIX_REGEX = Regex("""(?:^|\s+)-\s+YouTube\s*$""")

        private val VIDEO_RENDERER_ID_REGEX = Regex(""""videoRenderer"\s*:\s*\{[^{}]{0,160}"videoId"\s*:\s*"([A-Za-z0-9_-]{6,32})"""")
        private val TITLE_RUNS_PREFIX_REGEX = Regex(""""title"\s*:\s*\{\s*"runs"\s*:\s*\[\s*\{\s*"text"\s*:\s*"""")
        private val TITLE_SIMPLE_PREFIX_REGEX = Regex(""""title"\s*:\s*\{\s*"simpleText"\s*:\s*"""")
        private val HTML_ENTITY_REGEX = Regex("""&([a-zA-Z]+|#\d+|#x[0-9a-fA-F]+);""")

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(false)
                .build()
        }

        val defaultOkHttpFetch: (url: String) -> String? = { url ->
            try {
                if (!isAllowedYouTubeUrl(url)) {
                    null
                } else {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", DESKTOP_USER_AGENT)
                        .header("Accept-Language", ACCEPT_LANGUAGE)
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        val finalUrl = response.request.url.toString()
                        if (!response.isSuccessful || !isAllowedYouTubeUrl(finalUrl)) {
                            null
                        } else {
                            val body = response.body ?: return@use null
                            body.byteStream().use { stream ->
                                readBoundedUtf8(stream, MAX_HTML_BYTES)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun isAllowedYouTubeUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty() || trimmed.contains('\\')) return false
            val uri = parseUriOrNull(trimmed) ?: return false
            if (uri.isOpaque || uri.rawAuthority.isNullOrEmpty()) return false
            if (uri.rawUserInfo != null || uri.userInfo != null) return false
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            if (scheme != "https") return false
            if (uri.port != -1 && uri.port != 443) return false
            val host = uri.host?.lowercase(Locale.US) ?: return false
            return host in ALLOWED_YOUTUBE_HOSTS
        }

        fun extractVideoIdFromUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || containsUnsafeScheme(trimmed)) return null
            val candidateUrl = extractCandidateUrl(trimmed) ?: return null
            if (!isAllowedYouTubeUrl(candidateUrl)) return null
            val uri = parseUriOrNull(candidateUrl) ?: return null
            return extractVideoIdFromNormalizedUri(uri)
        }

        fun extractLiveVideoFromHtml(html: String): Pair<String, String?>? {
            if (html.isBlank()) return null
            val videoId = extractCanonicalLiveVideoId(html) ?: return null
            val title = extractHtmlPageTitle(html)
            return videoId to title
        }

        fun extractFirstSearchVideoFromHtml(html: String): Pair<String, String?>? {
            if (html.isBlank()) return null
            val match = VIDEO_RENDERER_ID_REGEX.find(html) ?: return null
            val videoId = match.groupValues[1]

            val sliceStart = match.range.last + 1
            val rawSlice = html.substring(sliceStart, minOf(html.length, sliceStart + 4096))
            val nextRendererIdx = rawSlice.indexOf("\"videoRenderer\"")
            val slice = if (nextRendererIdx >= 0) rawSlice.substring(0, nextRendererIdx) else rawSlice

            val rawTitle = extractJsonTitleFromRendererSlice(slice)
            val decodedTitle = rawTitle?.let { decodeTitleText(it) }?.takeIf { it.isNotEmpty() }
            return videoId to decodedTitle
        }

        internal fun readBoundedUtf8(stream: InputStream, maxBytes: Int = MAX_HTML_BYTES): String {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buffer.size, maxBytes - total)
                val read = stream.read(buffer, 0, toRead)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
            return out.toString("UTF-8")
        }

        private fun containsUnsafeScheme(text: String): Boolean =
            UNSAFE_START_SCHEME_REGEX.containsMatchIn(text) ||
                UNSAFE_EMBEDDED_SCHEME_REGEX.containsMatchIn(text)

        private fun extractCandidateUrl(trimmed: String): String? {
            val schemeMatch = SCHEME_URL_REGEX.find(trimmed)
            if (schemeMatch != null) {
                return schemeMatch.groupValues[1].replace(TRAILING_URL_PUNCT_REGEX, "")
            }
            val schemelessMatch = SCHEMELESS_YT_REGEX.find(trimmed)
            if (schemelessMatch != null) {
                return "https://${schemelessMatch.groupValues[1]}".replace(TRAILING_URL_PUNCT_REGEX, "")
            }
            return null
        }

        private fun parseUriOrNull(url: String): URI? = try {
            URI(url)
        } catch (_: Throwable) {
            null
        }

        private fun extractVideoIdFromNormalizedUri(uri: URI): String? {
            val host = uri.host?.lowercase(Locale.US) ?: return null
            val path = uri.path ?: ""

            if (host == "youtu.be") {
                val id = path.trimStart('/').substringBefore('/')
                return id.takeIf { VIDEO_ID_REGEX.matches(it) }
            }

            if (path == "/watch" || path == "/" || path.isEmpty()) {
                val v = parseQueryParams(uri.rawQuery)["v"]
                if (v != null && VIDEO_ID_REGEX.matches(v)) {
                    return v
                }
            }

            val pathMatch = DIRECT_PATH_VIDEO_REGEX.find(path)
            if (pathMatch != null) {
                return pathMatch.groupValues[1]
            }
            return null
        }

        private fun extractPlaylistIdFromNormalizedUri(uri: URI): String? {
            val path = uri.path ?: ""
            if (path != "/playlist") return null
            val listId = parseQueryParams(uri.rawQuery)["list"] ?: return null
            return listId.takeIf { PLAYLIST_ID_REGEX.matches(it) }
        }

        private fun extractChannelTargetFromNormalizedUri(uri: URI): ChannelTarget? {
            val path = uri.path ?: ""

            HANDLE_PATH_REGEX.matchEntire(path)?.let { match ->
                val handle = match.groupValues[1]
                val liveSuffix = if (match.groupValues[2].isNotEmpty()) "/live" else ""
                return ChannelTarget(
                    canonicalUrl = "https://www.youtube.com/$handle$liveSuffix",
                    liveFetchUrl = "https://www.youtube.com/$handle/live",
                    label = handle
                )
            }

            CHANNEL_ID_PATH_REGEX.matchEntire(path)?.let { match ->
                val channelId = match.groupValues[1]
                val liveSuffix = if (match.groupValues[2].isNotEmpty()) "/live" else ""
                return ChannelTarget(
                    canonicalUrl = "https://www.youtube.com/channel/$channelId$liveSuffix",
                    liveFetchUrl = "https://www.youtube.com/channel/$channelId/live",
                    label = channelId
                )
            }

            LEGACY_CHANNEL_PATH_REGEX.matchEntire(path)?.let { match ->
                val prefix = match.groupValues[1].lowercase(Locale.US)
                val name = match.groupValues[2]
                val liveSuffix = if (match.groupValues[3].isNotEmpty()) "/live" else ""
                return ChannelTarget(
                    canonicalUrl = "https://www.youtube.com/$prefix/$name$liveSuffix",
                    liveFetchUrl = "https://www.youtube.com/$prefix/$name/live",
                    label = name
                )
            }

            return null
        }

        private fun extractSearchQueryFromNormalizedUri(uri: URI): String? {
            val path = uri.path ?: ""
            if (path != "/results") return null
            return parseQueryParams(uri.rawQuery)["search_query"]?.trim()?.takeIf { it.isNotEmpty() }
        }

        private fun parseQueryParams(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrEmpty()) return emptyMap()
            val params = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
                val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
                val key = decodeUrlComponent(rawKey)
                val value = decodeUrlComponent(rawVal)
                if (key.isNotEmpty() && !params.containsKey(key)) {
                    params[key] = value
                }
            }
            return params
        }

        private fun decodeUrlComponent(value: String): String = try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Throwable) {
            ""
        }

        private fun extractCanonicalLiveVideoId(html: String): String? {
            for (linkMatch in LINK_TAG_REGEX.findAll(html)) {
                val attrs = linkMatch.groupValues[1]
                if (!REL_CANONICAL_REGEX.containsMatchIn(attrs)) continue
                val rawHref = HREF_ATTR_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
                val href = decodeHtmlEntities(rawHref).trim()
                val resolvedHref = if (href.startsWith("/watch?")) "https://www.youtube.com$href" else href
                extractVideoIdFromUrl(resolvedHref)?.let { return it }
            }

            for (metaMatch in META_TAG_REGEX.findAll(html)) {
                val attrs = metaMatch.groupValues[1]
                if (!OG_URL_PROP_REGEX.containsMatchIn(attrs)) continue
                val rawContent = CONTENT_ATTR_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
                val content = decodeHtmlEntities(rawContent).trim()
                extractVideoIdFromUrl(content)?.let { return it }
            }

            return null
        }

        private fun extractHtmlPageTitle(html: String): String? {
            val rawTitle = HTML_TITLE_REGEX.find(html)?.groupValues?.get(1) ?: return null
            val decoded = decodeTitleText(rawTitle)
            val stripped = decoded.replace(TRAILING_YOUTUBE_SUFFIX_REGEX, "").trim()
            return stripped.takeIf { it.isNotEmpty() && !it.equals("YouTube", ignoreCase = true) }
        }

        private fun extractJsonTitleFromRendererSlice(slice: String): String? {
            val prefixMatch = TITLE_RUNS_PREFIX_REGEX.find(slice)
                ?: TITLE_SIMPLE_PREFIX_REGEX.find(slice)
                ?: return null
            return extractJsonStringContent(slice, prefixMatch.range.last + 1)
        }

        private fun extractJsonStringContent(text: String, startAfterOpenQuote: Int): String? {
            val sb = StringBuilder()
            var i = startAfterOpenQuote
            while (i < text.length) {
                val c = text[i]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i + 1 >= text.length) return null
                        sb.append('\\').append(text[i + 1])
                        i += 2
                    }
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            return null
        }

        private fun decodeTitleText(raw: String): String =
            decodeHtmlEntities(decodeJsonEscapes(raw)).trim()

        private fun decodeJsonEscapes(input: String): String {
            if (!input.contains('\\')) return input
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '\\' && i + 1 < input.length) {
                    when (val next = input[i + 1]) {
                        '"' -> { sb.append('"'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'n', 'r', 't' -> { sb.append(' '); i += 2 }
                        'u' -> {
                            if (i + 5 < input.length) {
                                val hex = input.substring(i + 2, i + 6)
                                val code = hex.toIntOrNull(16)
                                if (code != null) {
                                    sb.append(code.toChar())
                                    i += 6
                                    continue
                                }
                            }
                            sb.append(c)
                            i++
                        }
                        else -> {
                            sb.append(c)
                            i++
                        }
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        private fun decodeHtmlEntities(input: String): String {
            if (!input.contains('&')) return input
            return HTML_ENTITY_REGEX.replace(input) { match ->
                val token = match.groupValues[1]
                when {
                    token == "amp" -> "&"
                    token == "quot" -> "\""
                    token == "apos" -> "'"
                    token == "lt" -> "<"
                    token == "gt" -> ">"
                    token == "nbsp" -> " "
                    token.startsWith("#x", ignoreCase = true) -> {
                        val code = token.substring(2).toIntOrNull(16)
                        codePointToStringOrOriginal(code, match.value)
                    }
                    token.startsWith("#") -> {
                        val code = token.substring(1).toIntOrNull(10)
                        codePointToStringOrOriginal(code, match.value)
                    }
                    else -> match.value
                }
            }
        }

        private fun codePointToStringOrOriginal(codePoint: Int?, original: String): String {
            if (codePoint == null || codePoint <= 0 || codePoint > Character.MAX_CODE_POINT) return original
            if (codePoint in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) return original
            return String(Character.toChars(codePoint))
        }
    }
}
