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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

/**
 * CandleStream (candlestream.xyz) provider.
 *
 * The site is a JS single-page app keyed by TMDB IDs:
 *   movie player: /watch/movie/{tmdbId}
 *   TV player:    /watch/tv/{tmdbId}/{season}/{episode}
 * Its search/catalogue are TMDB-shaped but served from a private /api/,
 * so metadata and search come from Cinemeta (key-free, IMDb-keyed, and its
 * meta documents carry the TMDB id as `moviedb_id`). Playback uses the same
 * embed servers the site itself offers on its player pages, keyed by TMDB id.
 */
class CandleStreamProvider : MainAPI() {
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
        // Pasting a candlestream.xyz watch link into search opens that title.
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
        val html = runCatching { app.get(url).text }.getOrDefault("")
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

        // TV: try to get the full episode list from Cinemeta by matching the TMDB id.
        val episodes = runCatching {
            val encoded = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
            val metas = mapper.readTree(app.get("$cinemeta/catalog/series/top/search=$encoded.json").text)
                .get("metas")
            // Catalog entries don't carry moviedb_id; check each candidate's meta doc.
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
        // url = https://candlestream.xyz/meta/{movie|series}/{imdbId}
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

    /** Embed servers observed on candlestream.xyz player pages, keyed by TMDB id. */
    private fun embeds(data: String): List<Pair<String, String>> {
        val parts = data.split(":")
        return when (parts.firstOrNull()) {
            "movie" -> {
                val id = parts.getOrNull(1) ?: return emptyList()
                listOf(
                    "Videasy" to "https://player.videasy.to/movie/$id?color=ff6b2c&overlay=true&autoPlay=true",
                    "VidKing" to "https://www.vidking.net/embed/movie/$id?color=ff6b2c&autoPlay=true",
                    "VidSync" to "https://vidsync.xyz/embed/movie/$id?theme=ff6b2c&autoPlay=true",
                    "VidNest" to "https://vidnest.fun/movie/$id?server=beta",
                    "Screenscape" to "https://screenscape.me/embed?tmdb=$id&type=movie",
                    "RiveStream" to "https://www.rivestream.app/embed?type=movie&id=$id"
                )
            }
            "tv" -> {
                val id = parts.getOrNull(1) ?: return emptyList()
                val season = parts.getOrNull(2) ?: return emptyList()
                val episode = parts.getOrNull(3) ?: return emptyList()
                listOf(
                    "Videasy" to "https://player.videasy.to/tv/$id/$season/$episode?color=ff6b2c&overlay=true&autoPlay=true&nextEpisode=true",
                    "VidKing" to "https://www.vidking.net/embed/tv/$id/$season/$episode?color=ff6b2c&autoPlay=true",
                    "VidSync" to "https://vidsync.xyz/embed/tv/$id/$season/$episode?theme=ff6b2c&autoPlay=true",
                    "VidNest" to "https://vidnest.fun/tv/$id/$season/$episode?server=beta",
                    "Screenscape" to "https://screenscape.me/embed?tmdb=$id&type=tv&season=$season&episode=$episode",
                    "RiveStream" to "https://www.rivestream.app/embed?type=tv&id=$id&season=$season&episode=$episode"
                )
            }
            else -> emptyList()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false

        // VidLink (one of CandleStream's servers) has a real API returning direct
        // stream URLs keyed by TMDB id; the embed pages themselves are JS players
        // with no stream URL in their HTML, so this is the reliable path.
        runCatching {
            val parts = data.split(":")
            val tmdbId = parts.getOrNull(1) ?: return@runCatching
            val enc = mapper.readTree(app.get("https://enc-dec.app/api/enc-vidlink?text=$tmdbId").text)
                .textOrNull("result") ?: return@runCatching
            val apiUrl = if (parts.firstOrNull() == "movie") {
                "https://vidlink.pro/api/b/movie/$enc"
            } else {
                "https://vidlink.pro/api/b/tv/$enc/${parts.getOrNull(2)}/${parts.getOrNull(3)}"
            }
            val headers = mapOf(
                "Referer" to "https://vidlink.pro/",
                "Origin" to "https://vidlink.pro"
            )
            val stream = mapper.readTree(app.get(apiUrl, headers = headers).text).get("stream")
            val qualities = stream?.get("qualities")
            qualities?.fields()?.forEach { (qualityKey, qualityData) ->
                val videoUrl = qualityData.textOrNull("url") ?: return@forEach
                found = true
                callback(
                    newExtractorLink(
                        "VidLink",
                        "VidLink ${qualityKey}p",
                        videoUrl,
                        if (videoUrl.contains(".m3u8")) ExtractorLinkType.M3U8
                        else ExtractorLinkType.VIDEO
                    ) {
                        referer = "https://filmboom.top/"
                        this.headers = mapOf(
                            "Referer" to "https://filmboom.top/",
                            "Origin" to "https://filmboom.top"
                        )
                        quality = qualityKey.toIntOrNull() ?: 0
                    }
                )
            }
            stream?.get("captions")?.forEach { caption ->
                val captionUrl = caption.textOrNull("url") ?: return@forEach
                val language = caption.textOrNull("language") ?: return@forEach
                subtitleCallback(SubtitleFile(language, captionUrl))
            }
        }

        for ((server, embedUrl) in embeds(data)) {
            // 1) CloudStream's built-in extractors, if one matches this host.
            runCatching {
                if (loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)) found = true
            }
            // 2) Generic fallback: scrape the embed page for direct stream URLs.
            runCatching {
                val html = app.get(embedUrl, referer = mainUrl).text.replace("\\/", "/")
                val streams = Regex("""https?://[^\s"'<>]+\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
                    .findAll(html).map { it.value }.distinct().take(5)
                for (stream in streams) {
                    found = true
                    callback(
                        newExtractorLink(
                            server,
                            server,
                            stream,
                            if (stream.contains(".m3u8")) ExtractorLinkType.M3U8
                            else ExtractorLinkType.VIDEO
                        ) {
                            referer = embedUrl
                        }
                    )
                }
            }
        }
        return found
    }
}
