package com.faselhd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class FaselHDX : MainAPI() {
    override var mainUrl = "https://faselhd.online"
    override var name = "FaselHDX"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    /*
     * FaselHD moved to a new, Cloudflare-free platform at faselhd.online.
     * Its pages are plain HTML served with an ordinary HTTP request, so the
     * provider no longer needs a WebView (which used to be the slow, fragile
     * part: it needed a working WebView on the device, it differed between
     * CloudStream versions and it could stall the whole home page while the
     * challenge was being solved).
     *
     * Every listing, detail page, search and player server is read directly:
     *  - /            home sections (cinema-card markup)
     *  - /recent      newest episodes (cinema-card markup)
     *  - /movies      movies  (list-movie markup, ?page=N)
     *  - /series      series  (list-movie markup, ?page=N)
     *  - /search?q=   search results
     *  - /ajax/embed  POST id=<server id> -> <iframe src="player url">
     *
     * The domain of the site changes from time to time, so a small mirror
     * list is kept: the first host that answers with a real page is reused,
     * which keeps the provider alive on phones and on TV boxes alike.
     */
    companion object {
        private const val REQUEST_TIMEOUT_MS = 20_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
        private val MIRRORS = listOf(
            "https://faselhd.online",
            "https://www.faselhd.cc",
            "https://faselhd.life",
        )
    }

    @Volatile private var workingHost: String? = null
    private val hostLock = Mutex()

    override val mainPage = mainPageOf(
        "/"       to "الرئيسية",
        "/recent" to "المضاف حديثًا",
        "/movies" to "أفلام",
        "/series" to "مسلسلات",
    )

    // ──────────────────────────────────────────────────────────────────────────
    // HTTP helpers (plain requests, no WebView, no Cloudflare solve)
    // ──────────────────────────────────────────────────────────────────────────

    private fun headers(referer: String? = null): Map<String, String> {
        val headers = HashMap<String, String>()
        headers["User-Agent"] = USER_AGENT
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        headers["Accept-Language"] = "ar,en-US;q=0.9,en;q=0.8"
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        return headers
    }

    private fun hosts(): List<String> {
        val current = workingHost
        if (current == null || MIRRORS.none { it == current }) return MIRRORS
        return listOf(current) + MIRRORS.filter { it != current }
    }

    /** Path (and query) of [url] on any of the known hosts. */
    private fun pathOf(url: String): String? {
        for (host in MIRRORS) {
            if (url.startsWith(host, ignoreCase = true)) {
                return url.substring(host.length).ifEmpty { "/" }
            }
        }
        return try {
            val uri = URI(url)
            val path = uri.rawPath?.ifEmpty { "/" } ?: return null
            path + (uri.rawQuery?.let { "?$it" } ?: "")
        } catch (_: Throwable) {
            null
        }
    }

    /** A real site page, as opposed to a Cloudflare challenge or an error page. */
    private fun isRealPage(doc: Document): Boolean {
        val title = doc.title()
        if (title.contains("Just a moment", ignoreCase = true)) return false
        if (title.contains("Attention Required", ignoreCase = true)) return false
        return doc.selectFirst(
            "div.app-content, div.app-wrapper, div.detail-content, " +
                    "div.cinema-watch, div.list-movie, article.cinema-card"
        ) != null
    }

    /**
     * Fetches [url] from the current host, falling back to the other mirrors
     * when the domain has moved or the host is unreachable.
     */
    private suspend fun fetch(url: String, referer: String? = null): Document? {
        val path = pathOf(url)
        val candidates = if (path == null) listOf(url) else hosts().map { it + path }
        for (candidate in candidates) {
            try {
                val doc = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    app.get(candidate, headers = headers(referer)).document
                }
                if (doc != null && isRealPage(doc)) {
                    val host = MIRRORS.firstOrNull { candidate.startsWith(it) }
                    if (host != null && host != workingHost) {
                        hostLock.withLock { workingHost = host }
                    }
                    return doc
                }
            } catch (_: Throwable) {
                // Try the next mirror.
            }
        }
        return null
    }

    /** Player iframe URL for one of the page's server buttons. */
    private suspend fun embedUrl(id: String, referer: String): String? {
        val host = workingHost?.takeIf { MIRRORS.any { m -> m == it } } ?: mainUrl
        val html = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                app.post(
                    "$host/ajax/embed",
                    data = mapOf("id" to id),
                    referer = referer,
                    headers = headers(referer)
                ).text
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        val iframe = Regex(
            """(?i)<iframe[^>]+src\s*=\s*["']([^"']+)["']"""
        ).find(html)?.groupValues?.get(1)
        if (!iframe.isNullOrBlank()) return iframe.replace("&amp;", "&").trim()

        // Some players are embedded with a source tag or a raw link.
        val direct = Regex(
            """(?i)https?://[^\s"'<>]+?\.(?:m3u8|mp4)[^\s"'<>]*"""
        ).find(html)?.value
        return direct?.replace("&amp;", "&")?.trim()
    }

    private fun absolute(value: String?, base: String = workingHost ?: mainUrl): String? {
        val url = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            url.startsWith("http", ignoreCase = true) -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$base$url"
            else -> "$base/$url"
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Home page
    // ──────────────────────────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = when {
            page <= 1 -> request.data
            request.data == "/" -> null
            else -> "${request.data}?page=$page"
        }
        val list = path?.let { fetch("$mainUrl$it") }?.let { parseCards(it) } ?: emptyList()
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> = searchResults(query)

    private suspend fun searchResults(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val encoded = try {
            URLEncoder.encode(query, "UTF-8")
        } catch (_: Throwable) {
            query
        }
        val doc = fetch("$mainUrl/search?q=$encoded") ?: return emptyList()
        return parseCards(doc)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Card parsing (shared by the home page, listings and search)
    // ──────────────────────────────────────────────────────────────────────────

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val results = ArrayList<SearchResponse>()
        for (node in doc.select("div.list-movie, article.cinema-card, article.cinema-poster-slide")) {
            val result = node.toSearchResult() ?: continue
            if (seen.add(result.url)) results.add(result)
        }
        return results
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("a.list-media")
            ?: selectFirst("a.cinema-poster")
            ?: selectFirst("div.list-caption a")
            ?: selectFirst("h3 a")
            ?: selectFirst("h2 a")
            ?: selectFirst("a[href]")
        val href = link?.attr("href")?.trim()?.takeIf { it.startsWith("http") || it.startsWith("/") }
            ?: return null

        val title = (
                selectFirst("a.list-title")?.text()
                    ?: selectFirst("div.cinema-card-caption h3")?.text()
                    ?: selectFirst("div.cinema-card-caption h2")?.text()
                    ?: selectFirst("h3")?.text()
                    ?: selectFirst("h2")?.text()
                    ?: link?.attr("aria-label")
                    ?: link?.attr("title")
                )
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val poster = absolute(
            selectFirst("div.media[data-src]")?.attr("data-src")
                ?: selectFirst("div.media[data-original]")?.attr("data-original")
                ?: selectFirst("img[data-src]")?.attr("data-src")
                ?: selectFirst("img[src]")?.attr("src")
        )

        val qualityText = selectFirst("div.quality")?.text()
            ?: selectFirst("span.cinema-quality")?.text()
            ?: selectFirst("span.cinema-poster-quality")?.text()
        val type = typeOf(title, href)

        return if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, href, type) {
                this.posterUrl = poster
                this.quality = getQualityFromString(qualityText)
            }
        } else {
            newMovieSearchResponse(title, href, type) {
                this.posterUrl = poster
                this.quality = getQualityFromString(qualityText)
            }
        }
    }

    /**
     * Episode pages are single watch pages: they are shown as movies in the
     * results (their page itself exposes the episode's servers).
     */
    private fun typeOf(title: String, href: String): TvType {
        val decoded = try {
            URLDecoder.decode(href, "UTF-8")
        } catch (_: Throwable) {
            href
        }
        val isEpisode = title.contains("حلقة") || decoded.contains("الحلقة")
        if (isEpisode) return TvType.Movie
        return when {
            title.contains("مسلسل") || decoded.contains("مسلسل") -> TvType.TvSeries
            title.contains("برنامج") || decoded.contains("برنامج") -> TvType.TvSeries
            title.contains("أنمي") || title.contains("انمي") -> TvType.Anime
            else -> TvType.Movie
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load (detail page)
    // ──────────────────────────────────────────────────────────────────────────

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url) ?: return null

        val title = doc.selectFirst("div.detail-text h1")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.title().substringBefore("|").trim()

        val poster = absolute(
            doc.selectFirst("div.detail-content div.cover img")?.attr("src")
                ?: doc.selectFirst("img.cinema-series-poster")?.attr("src")
        )
        val plot = metaValue(doc, "ملخص")
        // Movies combine both values in one row ("112 min تاريخ الإصدار 2026"),
        // series pages list them in two separate rows.
        val releaseInfo = metaValue(doc, "تاريخ الإصدار").orEmpty()
        val durationInfo = metaValue(doc, "مدة الفيديو").orEmpty()
        val year = Regex("""\b(?:19|20)\d{2}\b""").find(releaseInfo)?.value?.toIntOrNull()
            ?: Regex("""\b(?:19|20)\d{2}\b""").find(durationInfo)?.value?.toIntOrNull()
            ?: Regex("""\b(?:19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
        val duration = Regex("""(\d+)\s*(?:min|دقيقة)""").find(durationInfo)
            ?.groupValues?.get(1)?.toIntOrNull()
        val recommendations = parseCards(doc)

        val episodes = ArrayList<Episode>()
        val seenEpisodes = HashSet<String>()
        for (anchor in doc.select("div.episodes a[href]")) {
            val episodeUrl = anchor.attr("href").trim()
            if (episodeUrl.isEmpty() || !seenEpisodes.add(episodeUrl)) continue
            val label = anchor.selectFirst("div.episode")?.text()?.trim().orEmpty()
            val number = anchor.selectFirst("div.name")?.text()?.trim()?.toIntOrNull()
                ?: Regex("""(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()
            val episodeName = label.ifEmpty { number?.let { "الحلقة $it" } ?: "الحلقة" }
            episodes.add(newEpisode(episodeUrl) {
                name = episodeName
                episode = number
            })
        }

        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.duration = duration
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.recommendations = recommendations
            }
        }
    }

    private fun metaValue(doc: Document, label: String): String? =
        doc.select("div.video-attr, div.featured-attr, div.detail-attr")
            .firstOrNull { it.selectFirst("div.attr")?.text()?.contains(label) == true }
            ?.selectFirst("div.text")?.text()?.trim()
            ?.replace(Regex("""\s+"""), " ")
            ?.takeIf { it.isNotEmpty() }

    // ──────────────────────────────────────────────────────────────────────────
    // Load Links
    // Every server button carries the embed id; POST /ajax/embed returns the
    // player iframe, which is handed to the app's own extractors (Vidara,
    // Doodstream, Byse, Uqload, Vidmoly, Mxdrop, Lulustream, Vinovo, …).
    // ──────────────────────────────────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetch(data) ?: return false

        val servers = LinkedHashMap<String, String>()
        for (button in doc.select("button.btn-service")) {
            val id = button.attr("data-embed").trim()
            if (!id.matches(Regex("""[1-9][0-9]*"""))) continue
            val serverName = button.selectFirst("span.name")?.text()?.trim()
                ?: button.selectFirst("span.cinema-server-copy")?.text()?.trim()
                ?: "سيرفر"
            servers.putIfAbsent(id, serverName)
        }
        if (servers.isEmpty()) return false

        var found = false
        for ((id, serverName) in servers) {
            val playerUrl = embedUrl(id, data) ?: continue
            val resolved = try {
                loadExtractor(playerUrl, data, subtitleCallback, callback)
            } catch (_: Throwable) {
                false
            }
            if (resolved) {
                found = true
            } else if (directFallback(playerUrl, serverName, data, callback)) {
                found = true
            }
        }
        return found
    }

    /**
     * Last resort when no extractor matches the player host: read the player
     * page and use the stream URL it exposes.
     */
    private suspend fun directFallback(
        playerUrl: String,
        serverName: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                app.get(playerUrl, referer = referer, headers = headers(referer)).text
            }
        } catch (_: Throwable) {
            null
        } ?: return false

        val m3u8 = Regex("""(?i)https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""").find(html)?.value
        if (m3u8 != null) {
            val links = try {
                M3u8Helper.generateM3u8(serverName, m3u8, referer)
            } catch (_: Throwable) {
                emptyList()
            }
            if (links.isNotEmpty()) {
                links.forEach(callback)
                return true
            }
            return false
        }

        val mp4 = Regex("""(?i)https?://[^\s"'<>\\]+?\.mp4[^\s"'<>\\]*""").find(html)?.value
            ?: return false
        callback.invoke(
            newExtractorLink(serverName, serverName, mp4, ExtractorLinkType.VIDEO) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
