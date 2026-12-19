package com.mahanoriginal.candlestream

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CandleStream (candlestream.xyz) provider.
 *
 * Metadata and search come from Cinemeta (key-free, IMDb-keyed, carrying TMDB id
 * as `moviedb_id`). Playback extracts TMDB-keyed streams concurrently from multiple
 * independent backends split across non-enc-dec and enc-dec pools so a single
 * blocked helper domain cannot knock out all links.
 */
class CandleStreamProvider : MainAPI() {
    companion object {
        /**
         * Diagnostic controls:
         * - DEBUG_ON_ZERO_LINKS = true: stays invisible whenever real links work;
         *   only emits per-extractor stage diagnostics if ALL extractors return 0 links.
         * - DEBUG_ALWAYS = true: always emits per-extractor stage diagnostics alongside
         *   real links (useful to see which extractors succeed/fail on your network).
         * Set both to false once you no longer want diagnostic entries.
         */
        private const val DEBUG_ON_ZERO_LINKS = true
        private const val DEBUG_ALWAYS = false

        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val HTTP_TIMEOUT_SEC = 12L
        private const val EXTRACTOR_TIMEOUT_MS = 18_000L
    }

    override var mainUrl = "https://candlestream.xyz"
    override var name = "CandleStream"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true

    private val mapper = ObjectMapper()
    private val cinemeta = "https://v3-cinemeta.strem.io"

    override val mainPage = mainPageOf(
        "movie" to "Trending Movies",
        "series" to "Trending Series"
    )

    private fun JsonNode.textOrNull(field: String): String? =
        get(field)?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }

    private fun JsonNode.yearOrNull(): Int? =
        (textOrNull("releaseInfo") ?: textOrNull("year"))
            ?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }

    private fun parseJsonOrNull(raw: String): JsonNode? =
        runCatching { mapper.readTree(raw) }.getOrNull()

    private fun browserHeaders(
        referer: String? = null,
        origin: String? = null,
        extra: Map<String, String> = emptyMap()
    ): Map<String, String> = buildMap {
        put("User-Agent", BROWSER_UA)
        put("Accept", "*/*")
        put("Accept-Language", "en-US,en;q=0.9")
        if (referer != null) put("Referer", referer)
        if (origin != null) put("Origin", origin)
        putAll(extra)
    }

    private fun extractOrigin(url: String): String =
        Regex("""^https?://[^/]+""").find(url)?.value ?: url

    private fun resolveUrl(baseHost: String, path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> "${baseHost.trimEnd('/')}$path"
        else -> "${baseHost.trimEnd('/')}/$path"
    }

    private fun parseQuality(raw: String?): Int {
        if (raw.isNullOrBlank()) return Qualities.Unknown.value
        val digits = Regex("""(\d{3,4})""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            digits != null -> digits
            raw.contains("4k", true) || raw.contains("uhd", true) -> Qualities.P2160.value
            raw.contains("fhd", true) -> Qualities.P1080.value
            raw.contains("hd", true) -> Qualities.P720.value
            else -> Qualities.Unknown.value
        }
    }

    private fun sanitizeSnippet(text: String, maxLen: Int = 45): String =
        text.replace(Regex("""\s+"""), " ").trim().take(maxLen)

    private fun metaToSearchResponse(meta: JsonNode, type: String): SearchResponse? {
        val imdbId = meta.textOrNull("imdb_id") ?: meta.textOrNull("id") ?: return null
        if (!imdbId.startsWith("tt")) return null
        val title = meta.textOrNull("name") ?: return null
        val url = "$mainUrl/meta/$type/$imdbId"
        val poster = meta.textOrNull("poster")
        val year = meta.yearOrNull()
        return if (type == "movie") {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                this.year = year
            }
        }
    }

    private suspend fun catalog(type: String, extra: String): List<SearchResponse> {
        val url = "$cinemeta/catalog/$type/top$extra.json"
        val root = mapper.readTree(app.get(url).text)
        return root.get("metas")?.mapNotNull { metaToSearchResponse(it, type) } ?: emptyList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val type = request.data
        val extra = if (page > 1) "/skip=${(page - 1) * 100}" else ""
        val list = runCatching { catalog(type, extra) }.getOrDefault(emptyList())
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty())
    }

    /** A pasted candlestream.xyz watch link, e.g. /watch/movie/693134 or /watch/tv/1396/1/1. */
    private data class WatchLink(val type: String, val tmdbId: String, val season: Int?, val episode: Int?)

    private fun parseWatchLink(text: String): WatchLink? {
        val movie = Regex("""candlestream\.xyz/watch/movie/(\d+)""").find(text)
        if (movie != null) return WatchLink("movie", movie.groupValues[1], null, null)
        val tv = Regex("""candlestream\.xyz/watch/tv/(\d+)(?:/(\d+)/(\d+))?""").find(text)
        if (tv != null) return WatchLink(
            "series", tv.groupValues[1],
            tv.groupValues[2].toIntOrNull(), tv.groupValues[3].toIntOrNull()
        )
        return null
    }

    private fun watchUrl(link: WatchLink): String =
        if (link.type == "movie") "$mainUrl/watch/movie/${link.tmdbId}"
        else "$mainUrl/watch/tv/${link.tmdbId}/${link.season ?: 1}/${link.episode ?: 1}"

    override suspend fun search(query: String): List<SearchResponse> {
        parseWatchLink(query)?.let { link ->
            val url = watchUrl(link)
            return listOf(
                if (link.type == "movie") newMovieSearchResponse("CandleStream link", url, TvType.Movie)
                else newTvSeriesSearchResponse("CandleStream link", url, TvType.TvSeries)
            )
        }
        val encoded = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val movies = runCatching { catalog("movie", "/search=$encoded") }.getOrDefault(emptyList())
        val series = runCatching { catalog("series", "/search=$encoded") }.getOrDefault(emptyList())
        return (movies + series).distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    /** Load a candlestream.xyz watch link directly, using its server-rendered meta tags. */
    private suspend fun loadWatchLink(link: WatchLink): LoadResponse? {
        val url = watchUrl(link)
        val html = runCatching { app.get(url, headers = browserHeaders()).text }.getOrDefault("")
        fun metaTag(property: String): String? =
            Regex("""property="$property" content="([^"]*)"""").find(html)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.replace("&quot;", "\"")?.replace("&#39;", "'")
        val rawTitle = metaTag("og:title")?.removeSuffix(" | CandleStream")?.trim()
        val year = rawTitle?.let { Regex("""\((\d{4})\)$""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val title = rawTitle?.replace(Regex("""\s*\(\d{4}\)$"""), "")?.takeIf { it.isNotBlank() }
            ?: "CandleStream ${link.tmdbId}"
        val poster = metaTag("og:image")
        val plot = metaTag("og:description")

        if (link.type == "movie") {
            return newMovieLoadResponse(title, url, TvType.Movie, "movie:${link.tmdbId}") {
                posterUrl = poster
                backgroundPosterUrl = poster
                this.year = year
                this.plot = plot
            }
        }

        val episodes = runCatching {
            val encoded = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
            val metas = mapper.readTree(app.get("$cinemeta/catalog/series/top/search=$encoded.json").text)
                .get("metas")
            var videos: JsonNode? = null
            for (candidate in metas?.take(5) ?: emptyList()) {
                val imdbId = candidate.textOrNull("imdb_id") ?: candidate.textOrNull("id") ?: continue
                val meta = mapper.readTree(app.get("$cinemeta/meta/series/$imdbId.json").text).get("meta")
                if (meta?.textOrNull("moviedb_id") == link.tmdbId) {
                    videos = meta.get("videos")
                    break
                }
            }
            videos?.mapNotNull { video ->
                val season = video.get("season")?.asInt() ?: return@mapNotNull null
                val episode = video.get("episode")?.asInt() ?: return@mapNotNull null
                if (season == 0) return@mapNotNull null
                newEpisode("tv:${link.tmdbId}:$season:$episode") {
                    name = video.textOrNull("title") ?: video.textOrNull("name")
                    this.season = season
                    this.episode = episode
                    posterUrl = video.textOrNull("thumbnail")
                    description = video.textOrNull("overview") ?: video.textOrNull("description")
                }
            }?.takeIf { it.isNotEmpty() }
        }.getOrNull() ?: listOf(
            newEpisode("tv:${link.tmdbId}:${link.season ?: 1}:${link.episode ?: 1}") {
                name = "Episode ${link.episode ?: 1}"
                season = link.season ?: 1
                episode = link.episode ?: 1
            }
        )

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = poster
            backgroundPosterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        parseWatchLink(url)?.let { return loadWatchLink(it) }
        val parts = url.trimEnd('/').split("/")
        val imdbId = parts.lastOrNull() ?: return null
        val type = if (parts.getOrNull(parts.size - 2) == "series") "series" else "movie"

        val root = mapper.readTree(app.get("$cinemeta/meta/$type/$imdbId.json").text)
        val meta = root.get("meta") ?: return null
        val title = meta.textOrNull("name") ?: return null
        val tmdbId = meta.textOrNull("moviedb_id") ?: imdbId
        val poster = meta.textOrNull("poster")
        val background = meta.textOrNull("background")
        val plot = meta.textOrNull("description")
        val year = meta.yearOrNull()
        val tags = meta.get("genres")?.mapNotNull { it.asText().takeIf { g -> g.isNotBlank() } }
        val duration = meta.textOrNull("runtime")
            ?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }

        return if (type == "movie") {
            newMovieLoadResponse(title, url, TvType.Movie, "movie:$tmdbId") {
                posterUrl = poster
                backgroundPosterUrl = background
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
            }
        } else {
            val episodes = meta.get("videos")?.mapNotNull { video ->
                val season = video.get("season")?.asInt() ?: return@mapNotNull null
                val episode = video.get("episode")?.asInt() ?: return@mapNotNull null
                if (season == 0) return@mapNotNull null
                newEpisode("tv:$tmdbId:$season:$episode") {
                    name = video.textOrNull("title") ?: video.textOrNull("name")
                    this.season = season
                    this.episode = episode
                    posterUrl = video.textOrNull("thumbnail")
                    description = video.textOrNull("overview") ?: video.textOrNull("description")
                    date = video.textOrNull("released")?.let { released ->
                        runCatching {
                            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                                .parse(released)?.time
                        }.getOrNull() ?: runCatching {
                            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                                .parse(released.take(10))?.time
                        }.getOrNull()
                    }
                }
            } ?: emptyList()

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                posterUrl = poster
                backgroundPosterUrl = background
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
            }
        }
    }

    // -------------------------------------------------------------------------
    // Extraction layer
    // -------------------------------------------------------------------------

    private data class MediaRequest(
        val isMovie: Boolean,
        val tmdbId: String,
        val season: Int?,
        val episode: Int?
    )

    private fun parseMediaRequest(data: String): MediaRequest? {
        val parts = data.split(":")
        return when (parts.firstOrNull()) {
            "movie" -> {
                val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                MediaRequest(isMovie = true, tmdbId = id, season = null, episode = null)
            }
            "tv" -> {
                val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                val s = parts.getOrNull(2)?.toIntOrNull() ?: return null
                val e = parts.getOrNull(3)?.toIntOrNull() ?: return null
                MediaRequest(isMovie = false, tmdbId = id, season = s, episode = e)
            }
            else -> null
        }
    }

    private suspend fun emitSubtitles(
        node: JsonNode?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (node == null || !node.isArray) return
        for (item in node) {
            val url = item.textOrNull("url")
                ?: item.textOrNull("file")
                ?: item.textOrNull("src")
                ?: continue
            if (!url.startsWith("http")) continue
            val language = item.textOrNull("language")
                ?: item.textOrNull("label")
                ?: item.textOrNull("lang")
                ?: "English"
            subtitleCallback(newSubtitleFile(language, url))
        }
    }

    /**
     * 1) VixSrc (vixsrc.to) — ZERO dependency on enc-dec.app.
     * Single HTML fetch -> window.masterPlaylist { token, expires, url } -> direct HLS.
     */
    private suspend fun extractVixSrc(
        req: MediaRequest,
        callback: (ExtractorLink) -> Unit,
        found: AtomicBoolean
    ): String {
        val embedUrl = if (req.isMovie) {
            "https://vixsrc.to/movie/${req.tmdbId}"
        } else {
            "https://vixsrc.to/tv/${req.tmdbId}/${req.season}/${req.episode}"
        }
        val res = app.get(
            embedUrl,
            headers = browserHeaders(referer = "https://vixsrc.to/", origin = "https://vixsrc.to"),
            timeout = HTTP_TIMEOUT_SEC
        )
        if (!res.isSuccessful) {
            return "VixSrc: HTTP ${res.code} (${sanitizeSnippet(res.text)})"
        }
        val html = res.text
        val token = Regex("""['"]token['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
        val expires = Regex("""['"]expires['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
        val baseUrl = Regex("""window\.masterPlaylist\s*=\s*\{[\s\S]*?url\s*:\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1)
            ?: Regex("""url\s*:\s*['"](https?://[^'"]+/playlist/[^'"]+)['"]""")
                .find(html)?.groupValues?.get(1)

        if (token.isNullOrBlank() || expires.isNullOrBlank() || baseUrl.isNullOrBlank()) {
            return "VixSrc: HTTP 200 missing masterPlaylist (${sanitizeSnippet(html)})"
        }

        val cleanBase = baseUrl.replace("\\/", "/").replace("&amp;", "&")
        val sep = if (cleanBase.contains("?")) "&" else "?"
        val canPlayFhd = Regex("""window\.canPlayFHD\s*=\s*true""").containsMatchIn(html)
        val fhdParam = if (canPlayFhd) "&h=1" else ""
        val playlistUrl = "$cleanBase${sep}token=$token&expires=$expires$fhdParam&lang=en"

        found.set(true)
        callback(
            newExtractorLink(
                "VixSrc",
                "VixSrc (HLS)",
                playlistUrl,
                ExtractorLinkType.M3U8
            ) {
                referer = embedUrl
                headers = browserHeaders(referer = embedUrl, origin = "https://vixsrc.to")
                quality = if (canPlayFhd) Qualities.P1080.value else Qualities.P720.value
            }
        )
        return "VixSrc: OK (1 HLS)"
    }

    /**
     * 2) VidSrc -> Cloudnestra — ZERO dependency on enc-dec.app.
     * Embed iframe -> /rcp/ -> /prorcp/ or /srcrcp/ -> Playerjs file (.m3u8) + subtitles.
     */
    private suspend fun extractVidSrc(
        req: MediaRequest,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        found: AtomicBoolean
    ): String {
        val mirrors = listOf(
            "https://vidsrc.xyz",
            "https://vidsrc.net",
            "https://vidsrc.pm",
            "https://vidsrc.in"
        )
        val path = if (req.isMovie) {
            "/embed/movie/${req.tmdbId}"
        } else {
            "/embed/tv/${req.tmdbId}/${req.season}/${req.episode}"
        }

        var lastError = "no mirrors tried"
        for (mirror in mirrors) {
            val embedUrl = "$mirror$path"
            val embedRes = runCatching {
                app.get(embedUrl, headers = browserHeaders(referer = "$mirror/"), timeout = HTTP_TIMEOUT_SEC)
            }.getOrElse { e ->
                lastError = "$mirror err ${e.javaClass.simpleName}"
                continue
            }
            if (!embedRes.isSuccessful) {
                lastError = "$mirror HTTP ${embedRes.code}"
                continue
            }

            val embedHtml = embedRes.text
            val iframeSrc = Regex("""<iframe[^>]*id=["']player_iframe["'][^>]*src=["']([^"']+)["']""")
                .find(embedHtml)?.groupValues?.get(1)
                ?: Regex("""<iframe[^>]*src=["']([^"']+)["'][^>]*id=["']player_iframe["']""")
                    .find(embedHtml)?.groupValues?.get(1)
                ?: Regex("""<iframe[^>]*src=["']([^"']*(?:rcp|cloudnestra)[^"']*)["']""")
                    .find(embedHtml)?.groupValues?.get(1)

            if (iframeSrc.isNullOrBlank()) {
                lastError = "$mirror no iframe"
                continue
            }

            val rcpUrl = resolveUrl(mirror, iframeSrc)
            val rcpOrigin = extractOrigin(rcpUrl)
            val rcpRes = app.get(
                rcpUrl,
                headers = browserHeaders(referer = embedUrl, origin = mirror),
                timeout = HTTP_TIMEOUT_SEC
            )
            if (!rcpRes.isSuccessful) {
                lastError = "rcp HTTP ${rcpRes.code}"
                continue
            }

            val rcpHtml = rcpRes.text
            val proPath = Regex("""src\s*:\s*['"](/(?:pro|src)rcp/[^'"]+)['"]""")
                .find(rcpHtml)?.groupValues?.get(1)
                ?: Regex("""['"](https?://[^'"]+/(?:pro|src)rcp/[^'"]+)['"]""")
                    .find(rcpHtml)?.groupValues?.get(1)

            if (proPath.isNullOrBlank()) {
                lastError = "rcp no prorcp/turnstile"
                continue
            }

            val proUrl = resolveUrl(rcpOrigin, proPath)
            val proRes = app.get(
                proUrl,
                headers = browserHeaders(referer = rcpUrl, origin = rcpOrigin),
                timeout = HTTP_TIMEOUT_SEC
            )
            if (!proRes.isSuccessful) {
                lastError = "prorcp HTTP ${proRes.code}"
                continue
            }

            val proHtml = proRes.text.replace("\\/", "/")
            val fileField = Regex("""file\s*:\s*['"]([^'"]+)['"]""").find(proHtml)?.groupValues?.get(1)
            val candidateUrls = LinkedHashSet<String>()

            if (!fileField.isNullOrBlank()) {
                for (part in fileField.split(" or ")) {
                    val trimmed = part.trim()
                    if (trimmed.startsWith("http") && !trimmed.contains("{v")) {
                        candidateUrls.add(trimmed)
                    }
                }
            }
            if (candidateUrls.isEmpty()) {
                Regex("""https?://[^\s"'<>]+\.m3u8(?:\?[^\s"'<>]*)?""").findAll(proHtml).forEach { m ->
                    if (!m.value.contains("{v")) candidateUrls.add(m.value)
                }
            }

            // Parse Playerjs subtitle string: "[English]https://...vtt,[Spanish]https://...vtt"
            val subField = Regex("""subtitle\s*:\s*['"]([^'"]+)['"]""").find(proHtml)?.groupValues?.get(1)
            if (!subField.isNullOrBlank()) {
                Regex("""\[([^]]+)](https?://[^,\s'"]+)""").findAll(subField).forEach { m ->
                    subtitleCallback(newSubtitleFile(m.groupValues[1].trim(), m.groupValues[2].trim()))
                }
            }

            if (candidateUrls.isEmpty()) {
                lastError = "prorcp 0 streams"
                continue
            }

            var idx = 0
            for (streamUrl in candidateUrls.take(4)) {
                idx++
                found.set(true)
                val isHls = streamUrl.contains(".m3u8", true)
                callback(
                    newExtractorLink(
                        "VidSrc",
                        if (candidateUrls.size > 1) "VidSrc #$idx" else "VidSrc",
                        streamUrl,
                        if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        referer = "$rcpOrigin/"
                        headers = browserHeaders(referer = "$rcpOrigin/", origin = rcpOrigin)
                        quality = Qualities.Unknown.value
                    }
                )
            }
            return "VidSrc: OK ($idx via $mirror)"
        }
        return "VidSrc: $lastError"
    }

    /**
     * 3) VidNest (backend.vidnest.fun) — ZERO dependency on enc-dec.app.
     * Queries direct JSON endpoints for servers exposed by CandleStream's VidNest player.
     */
    private suspend fun extractVidNest(
        req: MediaRequest,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        found: AtomicBoolean
    ): String {
        val servers = listOf("hollymoviehd", "allmovies", "beta")
        var emitted = 0
        var lastError = "no servers matched"

        for (srv in servers) {
            val apiUrl = if (req.isMovie) {
                "https://backend.vidnest.fun/$srv/movie/${req.tmdbId}"
            } else {
                "https://backend.vidnest.fun/$srv/tv/${req.tmdbId}/${req.season}/${req.episode}"
            }
            val res = runCatching {
                app.get(
                    apiUrl,
                    headers = browserHeaders(
                        referer = "https://vidnest.fun/",
                        origin = "https://vidnest.fun",
                        extra = mapOf("Accept" to "application/json")
                    ),
                    timeout = HTTP_TIMEOUT_SEC
                )
            }.getOrElse { e ->
                lastError = "$srv ${e.javaClass.simpleName}"
                continue
            }

            if (!res.isSuccessful) {
                lastError = "$srv HTTP ${res.code}"
                continue
            }

            val root = parseJsonOrNull(res.text)
            if (root == null) {
                lastError = "$srv non-JSON"
                continue
            }

            val dataNode = root.get("data")?.takeIf { it.isObject } ?: root
            val directUrls = mutableListOf<Pair<String, String>>()

            (dataNode.textOrNull("url") ?: dataNode.textOrNull("stream") ?: dataNode.textOrNull("playlist"))
                ?.takeIf { it.startsWith("http") }
                ?.let { directUrls.add("Auto" to it) }

            val listNodes = listOfNotNull(
                dataNode.get("streams"),
                dataNode.get("sources"),
                dataNode.get("links")
            )
            for (arr in listNodes) {
                if (!arr.isArray) continue
                for (item in arr) {
                    val u = item.textOrNull("url") ?: item.textOrNull("file") ?: item.textOrNull("src") ?: continue
                    if (!u.startsWith("http")) continue
                    val q = item.textOrNull("quality") ?: item.textOrNull("label") ?: item.textOrNull("name") ?: "Auto"
                    directUrls.add(q to u)
                }
            }

            emitSubtitles(dataNode.get("subtitles"), subtitleCallback)
            emitSubtitles(dataNode.get("captions"), subtitleCallback)
            emitSubtitles(dataNode.get("tracks"), subtitleCallback)

            for ((label, streamUrl) in directUrls.distinctBy { it.second }) {
                emitted++
                found.set(true)
                val isHls = streamUrl.contains(".m3u8", true)
                callback(
                    newExtractorLink(
                        "VidNest",
                        "VidNest ($srv $label)",
                        streamUrl,
                        if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        referer = "https://vidnest.fun/"
                        headers = browserHeaders(referer = "https://vidnest.fun/", origin = "https://vidnest.fun")
                        quality = parseQuality(label)
                    }
                )
            }
            if (emitted >= 2) break
        }
        return if (emitted > 0) "VidNest: OK ($emitted)" else "VidNest: $lastError"
    }

    /**
     * 4) VidLink (vidlink.pro + enc-dec.app) — Verified API flow, hardened with browser UA,
     * support for BOTH `stream.playlist` (HLS) and `stream.qualities` (MP4/HLS),
     * host-appropriate Referer/Origin headers, and `newSubtitleFile`.
     */
    private suspend fun extractVidLink(
        req: MediaRequest,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        found: AtomicBoolean
    ): String {
        val encUrl = "https://enc-dec.app/api/enc-vidlink?text=${URLEncoder.encode(req.tmdbId, "UTF-8")}"
        val encRes = app.get(
            encUrl,
            headers = browserHeaders(extra = mapOf("Accept" to "application/json")),
            timeout = HTTP_TIMEOUT_SEC
        )
        if (!encRes.isSuccessful) {
            return "VidLink: enc HTTP ${encRes.code} (${sanitizeSnippet(encRes.text)})"
        }
        val enc = parseJsonOrNull(encRes.text)?.textOrNull("result")
            ?: return "VidLink: enc invalid JSON (${sanitizeSnippet(encRes.text)})"

        val apiUrl = if (req.isMovie) {
            "https://vidlink.pro/api/b/movie/$enc"
        } else {
            "https://vidlink.pro/api/b/tv/$enc/${req.season}/${req.episode}"
        }
        val apiHeaders = browserHeaders(
            referer = "https://vidlink.pro/",
            origin = "https://vidlink.pro",
            extra = mapOf("Accept" to "application/json, */*")
        )
        val apiRes = app.get(apiUrl, headers = apiHeaders, timeout = HTTP_TIMEOUT_SEC)
        if (!apiRes.isSuccessful) {
            return "VidLink: api HTTP ${apiRes.code} (${sanitizeSnippet(apiRes.text)})"
        }

        val root = parseJsonOrNull(apiRes.text)
            ?: return "VidLink: api non-JSON (${sanitizeSnippet(apiRes.text)})"
        val stream = root.get("stream")
            ?: return "VidLink: missing stream (${sanitizeSnippet(apiRes.text)})"

        var emitted = 0

        // HLS master playlist (commonly returned by VidLink alongside or instead of `qualities`)
        stream.textOrNull("playlist")?.takeIf { it.startsWith("http") }?.let { playlistUrl ->
            emitted++
            found.set(true)
            callback(
                newExtractorLink(
                    "VidLink",
                    "VidLink (HLS)",
                    playlistUrl,
                    ExtractorLinkType.M3U8
                ) {
                    referer = "https://vidlink.pro/"
                    headers = browserHeaders(referer = "https://vidlink.pro/", origin = "https://vidlink.pro")
                    quality = Qualities.Unknown.value
                }
            )
        }

        // Direct quality map (MP4 / HLS)
        val qualities = stream.get("qualities")
        if (qualities != null && qualities.isObject) {
            val fields = qualities.fields()
            while (fields.hasNext()) {
                val entry = fields.next()
                val qualityKey = entry.key
                val qualityData = entry.value
                val videoUrl = qualityData.textOrNull("url") ?: continue
                if (!videoUrl.startsWith("http")) continue

                val parsedQ = parseQuality(qualityKey)
                val displayQ = if (parsedQ != Qualities.Unknown.value) "${parsedQ}p" else qualityKey
                val isFilmboom = videoUrl.contains("hakunaymatata", true) ||
                    videoUrl.contains("filmboom", true)
                val playOrigin = if (isFilmboom) "https://filmboom.top" else "https://vidlink.pro"
                val playReferer = "$playOrigin/"
                val rawType = qualityData.textOrNull("type").orEmpty()
                val isHls = videoUrl.contains(".m3u8", true) ||
                    rawType.contains("hls", true) ||
                    rawType.contains("mpegurl", true)

                emitted++
                found.set(true)
                callback(
                    newExtractorLink(
                        "VidLink",
                        "VidLink $displayQ",
                        videoUrl,
                        if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        referer = playReferer
                        headers = browserHeaders(referer = playReferer, origin = playOrigin)
                        quality = parsedQ
                    }
                )
            }
        }

        emitSubtitles(stream.get("captions"), subtitleCallback)
        return if (emitted > 0) "VidLink: OK ($emitted)" else "VidLink: 0 streams in JSON"
    }

    /**
     * 5 & 6) Shared hardened CSRF-POST extractor for VidFast (vidfast.pro / vidfast.vc)
     * and VidCore (vidcore.io), using browser UA, X-CSRF-Token, X-Requested-With,
     * dynamic Origin/Referer, and explicit `{}` JSON body to avoid HTTP 400.
     */
    private suspend fun extractEncDecCsrf(
        providerName: String,
        hosts: List<String>,
        encSlug: String,
        req: MediaRequest,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        found: AtomicBoolean
    ): String {
        val path = if (req.isMovie) {
            "/movie/${req.tmdbId}"
        } else {
            "/tv/${req.tmdbId}/${req.season}/${req.episode}"
        }

        var embedUrl = ""
        var activeHost = ""
        var rawToken: String? = null
        var lastError = "no host reached"

        for (host in hosts) {
            val candidateUrl = "$host$path"
            val pageRes = runCatching {
                app.get(
                    candidateUrl,
                    headers = browserHeaders(referer = "$host/", origin = host),
                    timeout = HTTP_TIMEOUT_SEC
                )
            }.getOrElse { e ->
                lastError = "$host ${e.javaClass.simpleName}"
                continue
            }
            if (!pageRes.isSuccessful) {
                lastError = "$host HTTP ${pageRes.code}"
                continue
            }
            val html = pageRes.text
            val token = Regex("""\\"(?:en|token)\\"\s*:\s*\\"([^\\"]{16,})\\"""")
                .find(html)?.groupValues?.get(1)
                ?: Regex(""""(?:en|token)"\s*:\s*"([^"]{16,})"""")
                    .find(html)?.groupValues?.get(1)
            if (!token.isNullOrBlank()) {
                embedUrl = candidateUrl
                activeHost = host
                rawToken = token
                break
            } else {
                lastError = "$host HTTP 200 no token"
            }
        }

        val token = rawToken ?: return "$providerName: $lastError"

        // Step 2: encrypt token & obtain server/stream endpoints via enc-dec.app
        val encRes = app.get(
            "https://enc-dec.app/api/enc-$encSlug?text=${URLEncoder.encode(token, "UTF-8")}",
            headers = browserHeaders(extra = mapOf("Accept" to "application/json")),
            timeout = HTTP_TIMEOUT_SEC
        )
        if (!encRes.isSuccessful) {
            return "$providerName: enc HTTP ${encRes.code}"
        }
        val encResult = parseJsonOrNull(encRes.text)?.get("result")
            ?: return "$providerName: enc bad JSON"

        val serversRawUrl = encResult.textOrNull("servers")
            ?: return "$providerName: enc missing servers"
        val streamRawBase = encResult.textOrNull("stream")
            ?: return "$providerName: enc missing stream"
        val csrfToken = encResult.textOrNull("token")

        val serversUrl = resolveUrl(activeHost, serversRawUrl)
        val streamBase = resolveUrl(activeHost, streamRawBase)
        val apiOrigin = extractOrigin(serversUrl)

        val postHeaders = browserHeaders(
            referer = embedUrl,
            origin = apiOrigin,
            extra = buildMap {
                put("Accept", "application/json, text/plain, */*")
                put("X-Requested-With", "XMLHttpRequest")
                if (!csrfToken.isNullOrBlank()) put("X-CSRF-Token", csrfToken)
            }
        )

        // Step 3: POST servers endpoint with explicit `{}` JSON body
        val srvRes = app.post(
            serversUrl,
            headers = postHeaders,
            json = "{}",
            timeout = HTTP_TIMEOUT_SEC
        )
        if (!srvRes.isSuccessful) {
            return "$providerName: servers POST HTTP ${srvRes.code}"
        }

        val srvEncrypted = extractEncryptedPayload(srvRes.text)
            ?: return "$providerName: empty servers payload"

        // Step 4: decrypt server list
        val decSrvRes = app.post(
            "https://enc-dec.app/api/dec-$encSlug",
            headers = browserHeaders(extra = mapOf("Accept" to "application/json")),
            json = mapper.writeValueAsString(mapOf("text" to srvEncrypted)),
            timeout = HTTP_TIMEOUT_SEC
        )
        if (!decSrvRes.isSuccessful) {
            return "$providerName: dec-servers HTTP ${decSrvRes.code}"
        }

        val decSrvResultNode = parseJsonOrNull(decSrvRes.text)?.get("result")
        val serversArray = when {
            decSrvResultNode == null -> null
            decSrvResultNode.isArray -> decSrvResultNode
            decSrvResultNode.isTextual -> parseJsonOrNull(decSrvResultNode.asText())
            else -> null
        }
        if (serversArray == null || !serversArray.isArray || serversArray.size() == 0) {
            return "$providerName: 0 servers after decrypt"
        }

        // Step 5: resolve up to 4 servers
        var emitted = 0
        var lastStreamErr = "no server yielded stream"
        val limit = minOf(serversArray.size(), 4)
        for (i in 0 until limit) {
            val srv = serversArray.get(i)
            val srvName = srv.textOrNull("name") ?: "S${i + 1}"
            val srvData = srv.textOrNull("data") ?: continue
            val srvStreamUrl = "${streamBase.trimEnd('/')}/$srvData"

            val stRes = runCatching {
                app.post(
                    srvStreamUrl,
                    headers = postHeaders,
                    json = "{}",
                    timeout = HTTP_TIMEOUT_SEC
                )
            }.getOrElse { e ->
                lastStreamErr = "$srvName ${e.javaClass.simpleName}"
                continue
            }
            if (!stRes.isSuccessful) {
                lastStreamErr = "$srvName HTTP ${stRes.code}"
                continue
            }

            val stEncrypted = extractEncryptedPayload(stRes.text) ?: continue
            val decStRes = runCatching {
                app.post(
                    "https://enc-dec.app/api/dec-$encSlug",
                    headers = browserHeaders(extra = mapOf("Accept" to "application/json")),
                    json = mapper.writeValueAsString(mapOf("text" to stEncrypted)),
                    timeout = HTTP_TIMEOUT_SEC
                )
            }.getOrNull() ?: continue

            if (!decStRes.isSuccessful) {
                lastStreamErr = "dec-stream HTTP ${decStRes.code}"
                continue
            }

            val decResultRaw = parseJsonOrNull(decStRes.text)?.get("result") ?: continue
            val streamObj = if (decResultRaw.isTextual) {
                parseJsonOrNull(decResultRaw.asText()) ?: continue
            } else {
                decResultRaw
            }

            val finalUrl = streamObj.textOrNull("url")
                ?: streamObj.textOrNull("stream")
                ?: streamObj.get("stream")?.textOrNull("playlist")
                ?: continue
            if (!finalUrl.startsWith("http")) continue

            emitSubtitles(streamObj.get("tracks"), subtitleCallback)
            emitSubtitles(streamObj.get("subtitles"), subtitleCallback)
            emitSubtitles(streamObj.get("captions"), subtitleCallback)

            emitted++
            found.set(true)
            val isHls = finalUrl.contains(".m3u8", true)
            callback(
                newExtractorLink(
                    providerName,
                    "$providerName - $srvName",
                    finalUrl,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    referer = "$apiOrigin/"
                    headers = browserHeaders(referer = "$apiOrigin/", origin = apiOrigin)
                    quality = Qualities.Unknown.value
                }
            )
        }
        return if (emitted > 0) "$providerName: OK ($emitted)" else "$providerName: $lastStreamErr"
    }

    private fun extractEncryptedPayload(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val node = parseJsonOrNull(trimmed)
            val extracted = node?.textOrNull("result")
                ?: node?.textOrNull("data")
                ?: node?.textOrNull("text")
            if (!extracted.isNullOrBlank()) return extracted
        }
        return trimmed.trim('"').takeIf { it.isNotBlank() }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val req = parseMediaRequest(data) ?: return false
        val found = AtomicBoolean(false)
        val diagnostics = CopyOnWriteArrayList<String>()

        suspend fun runIsolated(tag: String, block: suspend () -> String) {
            val status = try {
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    block()
                } ?: "$tag: TIMEOUT (${EXTRACTOR_TIMEOUT_MS / 1000}s)"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                "$tag: EXC ${t.javaClass.simpleName}: ${sanitizeSnippet(t.message.orEmpty(), 35)}"
            }
            diagnostics.add(status)
        }

        coroutineScope {
            val tasks = listOf(
                // --- Independent pool (no enc-dec.app dependency) ---
                async { runIsolated("VixSrc") { extractVixSrc(req, callback, found) } },
                async { runIsolated("VidSrc") { extractVidSrc(req, subtitleCallback, callback, found) } },
                async { runIsolated("VidNest") { extractVidNest(req, subtitleCallback, callback, found) } },
                // --- enc-dec.app pool ---
                async { runIsolated("VidLink") { extractVidLink(req, subtitleCallback, callback, found) } },
                async {
                    runIsolated("VidFast") {
                        extractEncDecCsrf(
                            providerName = "VidFast",
                            hosts = listOf("https://vidfast.pro", "https://vidfast.vc"),
                            encSlug = "vidfast",
                            req = req,
                            subtitleCallback = subtitleCallback,
                            callback = callback,
                            found = found
                        )
                    }
                },
                async {
                    runIsolated("VidCore") {
                        extractEncDecCsrf(
                            providerName = "VidCore",
                            hosts = listOf("https://vidcore.io"),
                            encSlug = "vidcore",
                            req = req,
                            subtitleCallback = subtitleCallback,
                            callback = callback,
                            found = found
                        )
                    }
                }
            )
            tasks.awaitAll()
        }

        if (DEBUG_ALWAYS || (DEBUG_ON_ZERO_LINKS && !found.get())) {
            diagnostics.add(0, "Input: $data")
            for ((index, msg) in diagnostics.withIndex()) {
                found.set(true)
                callback(
                    newExtractorLink(
                        "DEBUG",
                        "DEBUG $msg",
                        "https://127.0.0.1/debug/$index.mp4",
                        ExtractorLinkType.VIDEO
                    ) {
                        quality = Qualities.Unknown.value
                    }
                )
            }
        }

        return found.get()
    }
}
