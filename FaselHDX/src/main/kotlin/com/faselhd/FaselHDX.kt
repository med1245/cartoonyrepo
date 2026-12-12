package com.faselhd

import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * faselhd.cc, with faselhd.online as a mirror.
 *
 * 1. The site is read from faselhd.cc. Cloudflare protects it, so one WebView
 *    gets the cf_clearance cookie, and the plugin sends that cookie with every
 *    request. This uses only APIs that are the same in every CloudStream
 *    version (app.get/app.post, WebViewResolver).
 * 2. If the device cannot pass the check (an Android TV WebView is often
 *    refused as an old browser), the plugin switches to faselhd.online for the
 *    rest of the session. That host has the same catalog and needs no check,
 *    so the TV still shows the home page, search, details and links.
 */
class FaselHDX : MainAPI() {
    private val site = "https://www.faselhd.cc"
    private val mirror = "https://faselhd.online"

    override var mainUrl = site
    override var name = "FaselHDX"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    // The first Cloudflare solve is slow, and the app kills a section at 30 s.
    override val getMainPageTimeoutMs: Long? = 120_000L
    override val loadLinksTimeoutMs: Long? = 90_000L

    companion object {
        private const val CF_TTL_MS = 20 * 60 * 1000L      // reuse a working cookie
        private const val CF_SOLVE_TIMEOUT_MS = 45_000L    // WebView budget
        private const val REQUEST_TIMEOUT_MS = 25_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
    }

    /** A home row; [mirrorPath] is null when the mirror has no such list. */
    private data class Row(val label: String, val ccPath: String, val mirrorPath: String?)

    private val rows = listOf(
        Row("المضاف حديثاَ", "/most_recent", "/recent"),
        Row("مسلسلات", "/series", "/series"),
        Row("أفلام", "/movies", "/movies"),
        Row("مسلسلات آسيوية", "/asian-series", "/category/مسلسلات-آسيوية/"),
        Row("الأنمي", "/anime", "/category/مسلسلات-أنمي/"),
        Row("أفلام آسيوية", "/asian-movies", "/category/أفلام-آسيوية/"),
        Row("أفلام أنمي", "/anime-movies", "/category/أفلام-أنمي/"),
        Row("أفلام مدبلجة", "/dubbed-movies", null),
        Row("أفلام هندية", "/hindi", null),
        Row("البرامج التلفزيونية", "/tvshows", null),
    )

    override val mainPage = mainPageOf(*rows.map { "$site${it.ccPath}" to it.label }.toTypedArray())

    @Volatile private var mirrorMode = false
    @Volatile private var cfCookie: String? = null
    @Volatile private var cfSolvedAt = 0L
    private val cfLock = Mutex()
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Gets the clearance while the app loads the plugins, not on first visit. */
    fun prewarm() {
        warmScope.launch {
            delay(3_000)
            try {
                ensureCf()
            } catch (_: Throwable) {
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Cloudflare clearance
    // ──────────────────────────────────────────────────────────────────────────

    private fun jarCookie(): String? = try {
        CookieManager.getInstance()?.getCookie(site)?.takeIf { it.contains("cf_clearance") }
    } catch (_: Throwable) {
        null
    }

    private fun fresh(): String? {
        val cookie = cfCookie ?: return null
        return if (System.currentTimeMillis() - cfSolvedAt <= CF_TTL_MS) cookie else null
    }

    private suspend fun ensureCf(): String? {
        fresh()?.let { return it }
        // A cookie from an earlier app start is still in the cookie jar.
        jarCookie()?.let {
            cfCookie = it
            cfSolvedAt = System.currentTimeMillis()
            return it
        }
        return cfLock.withLock {
            // Home sections ask at the same time; only one solve may run.
            val current = cfCookie
            if (current != null && System.currentTimeMillis() - cfSolvedAt < 60_000L) {
                return@withLock current
            }
            val solved = solveCf()
            cfCookie = solved
            cfSolvedAt = if (solved != null) System.currentTimeMillis() else 0L
            solved
        }
    }

    /** Opens one hidden WebView and keeps the clearance cookie it receives. */
    private suspend fun solveCf(): String? {
        val before = jarCookie()
        var captured: String? = null
        try {
            WebViewResolver(
                interceptUrl = Regex(".^"),          // never stop on a URL
                additionalUrls = listOf(Regex(".")),
                userAgent = USER_AGENT,
                useOkhttp = false,                   // OkHttp breaks the cookies
                timeout = CF_SOLVE_TIMEOUT_MS
            ).resolveUsingWebView("$site/") { request: Request ->
                val cookie = request.header("Cookie")
                if (cookie != null && cookie.contains("cf_clearance")) {
                    captured = cookie
                    true
                } else {
                    false
                }
            }
        } catch (_: Throwable) {
        }

        val cookie = captured ?: jarCookie()?.takeIf { it != before } ?: return null
        try {
            val manager = CookieManager.getInstance()
            manager.setCookie(site, cookie)
            manager.setCookie("https://faselhd.cc", cookie)
            manager.flush()
        } catch (_: Throwable) {
        }
        return cookie
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Requests
    // ──────────────────────────────────────────────────────────────────────────

    private fun ccHeaders(): Map<String, String> {
        val headers = HashMap<String, String>()
        headers["User-Agent"] = USER_AGENT
        (cfCookie ?: jarCookie())?.let { headers["Cookie"] = it }
        return headers
    }

    private fun isChallenge(doc: Document): Boolean {
        val title = doc.selectFirst("title")?.text().orEmpty()
        return title.contains("Just a moment", ignoreCase = true) ||
                title.contains("Attention Required", ignoreCase = true) ||
                doc.selectFirst("form#challenge-form, div#cf-challenge-stage") != null
    }

    private suspend fun fetch(url: String, referer: String? = null): Document? = try {
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            app.get(url, referer = referer, headers = ccHeaders()).document
        }
    } catch (_: Throwable) {
        null
    }

    /** A faselhd.cc page, or null when Cloudflare blocks this device. */
    private suspend fun ccPage(url: String, referer: String? = null): Document? {
        var doc = fetch(url, referer)
        if (doc != null && !isChallenge(doc)) return doc

        if (ensureCf() == null) return doc?.takeIf { !isChallenge(it) }
        doc = fetch(url, referer)
        if (doc != null && !isChallenge(doc)) return doc

        cfCookie = null   // not accepted: solve again on the next visit
        cfSolvedAt = 0L
        return null
    }

    /** A faselhd.online page. The mirror needs no check. */
    private suspend fun mirrorPage(url: String): Document? = try {
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        }
    } catch (_: Throwable) {
        null
    }

    private fun toMirror(url: String): String =
        if (url.startsWith(site)) mirror + url.removePrefix(site) else url

    // ──────────────────────────────────────────────────────────────────────────
    // Main Page
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val row = rows.firstOrNull { request.data.endsWith(it.ccPath) } ?: rows.first()

        if (!mirrorMode) {
            val doc = ccPage(ccPageUrl(row, page))
            if (doc != null) {
                // Listings use div.postDiv, the home page uses div.blockMovie.
                val list = doc.select("div.postDiv, div.blockMovie").mapNotNull { it.ccCard() }
                return newHomePageResponse(request, list)
            }
            mirrorMode = true
        }

        val path = row.mirrorPath ?: return newHomePageResponse(request, emptyList())
        val doc = mirrorPage(mirrorPageUrl(path, page))
            ?: return newHomePageResponse(request, emptyList())
        // The mirror home page uses article.cinema-card, listings div.list-movie.
        val list = doc.select("article.cinema-card, div.list-movie").mapNotNull { it.mirrorCard() }
        return newHomePageResponse(request, list)
    }

    private fun ccPageUrl(row: Row, page: Int): String {
        val base = "$site${row.ccPath}"
        return if (page == 1) base else "$base/page/$page"
    }

    private fun mirrorPageUrl(path: String, page: Int): String {
        val base = "$mirror$path"
        return when {
            page == 1 -> base
            path == "/recent" -> "$base/$page"
            else -> "$base?page=$page"
        }
    }

    private fun Element.ccCard(): SearchResponse? {
        val href = selectFirst("a")?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val title = selectFirst("div.h1, div.h5, .h1, .h5")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val img = selectFirst("div.imgdiv-class img") ?: selectFirst("img")
        var posterUrl = img?.attr("data-src")?.trim().orEmpty().ifEmpty { img?.attr("src") }
        if (!posterUrl.isNullOrEmpty() && posterUrl.startsWith("//"))
            posterUrl = "https:$posterUrl"
        val quality = selectFirst("span.quality")?.text()
        return newMovieSearchResponse(title, href, TvType.Movie) {
            if (!posterUrl.isNullOrEmpty()) this.posterUrl = posterUrl
            this.quality = getQualityFromString(quality)
        }
    }

    private fun Element.mirrorCard(): SearchResponse? {
        val link = selectFirst("a.cinema-poster") ?: selectFirst("a.list-media") ?: selectFirst("a")
        val href = link?.attr("href")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val title = (selectFirst("div.cinema-card-caption h2 a")
            ?: selectFirst("a.list-title") ?: selectFirst("h2 a"))?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val img = selectFirst("img")
        var posterUrl = img?.attr("src")?.trim().orEmpty()
            .ifEmpty { img?.attr("data-src").orEmpty() }
            .ifEmpty { selectFirst("div.media")?.attr("data-src").orEmpty() }
        if (posterUrl.startsWith("//")) posterUrl = "https:$posterUrl"
        val quality = selectFirst("span.cinema-quality")?.text() ?: selectFirst("div.quality")?.text()
        return newMovieSearchResponse(title, href, TvType.Movie) {
            if (posterUrl.isNotEmpty()) this.posterUrl = posterUrl
            this.quality = getQualityFromString(quality)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Search
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> {
        if (!mirrorMode) {
            val first = ccSearchAjax(query)
            if (first != null) return first.select("div.postDiv").mapNotNull { it.ccCard() }
            if (ensureCf() != null) {
                val retry = ccSearchAjax(query)
                if (retry != null) return retry.select("div.postDiv").mapNotNull { it.ccCard() }
            }
            mirrorMode = true
        }

        val doc = mirrorPage("$mirror/search?q=" + URLEncoder.encode(query, "UTF-8"))
            ?: return emptyList()
        return doc.select("article.cinema-card, div.list-movie").mapNotNull { it.mirrorCard() }
    }

    /** The site's live search endpoint (the /?s= route is 403); null on a challenge. */
    private suspend fun ccSearchAjax(query: String): Document? {
        val doc = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                app.post(
                    "$site/wp-admin/admin-ajax.php",
                    data = mapOf("action" to "dtc_live", "trsearch" to query),
                    referer = site,
                    headers = ccHeaders() + mapOf("X-Requested-With" to "XMLHttpRequest")
                ).document
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        return if (isChallenge(doc)) null else doc
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        if (!mirrorMode) {
            val doc = ccPage(url)
            if (doc != null) return parseCc(doc, url)
            mirrorMode = true
        }

        val (doc, pageUrl) = mirrorDetail(toMirror(url)) ?: return null
        return parseMirror(doc, pageUrl)
    }

    private suspend fun parseCc(doc: Document, url: String): LoadResponse? {
        val title = doc.selectFirst(".singleInfo .title, .singleInfo h1, div.title")
            ?.ownText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("title")?.text()
                ?.replace(" - فاصل إعلاني FaselHD", "")
                ?.replace(" - فاصل إعلاني", "")
                ?.trim() ?: ""
        val poster = doc.selectFirst("div.posterImg img")?.attr("src")?.trim()
        val desc = doc.selectFirst("div.singleDesc p")?.text()
        val infoRows = doc.select("div#singleList div[class*=col-]")
        val year = infoRows.find { it.text().contains("سنة الإنتاج") }
            ?.text()?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val duration = infoRows.find { it.text().contains("مدة") }
            ?.text()?.substringAfter(":")?.trim()?.filter(Char::isDigit)?.toIntOrNull()
        val episodes = doc.select("div#epAll a").mapNotNull { el ->
            val epUrl = el.attr("href").trim()
            if (epUrl.isEmpty()) return@mapNotNull null
            val epTitle = el.text().trim()
            val epNum = Regex("""الحلقة\s*(\d+)""").find(epTitle)
                ?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epUrl) { name = epTitle; episode = epNum }
        }
        val recommendations = doc.select("div.postDiv").mapNotNull { it.ccCard() }
        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.year = year
                this.plot = desc; this.duration = duration
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.year = year
                this.plot = desc; this.recommendations = recommendations
            }
        }
    }

    /** A mirror detail page and its URL, found directly or through search. */
    private suspend fun mirrorDetail(url: String): Pair<Document, String>? {
        val doc = mirrorPage(url)
        if (doc != null && doc.selectFirst("h1") != null) return doc to url

        val slug = try {
            URLDecoder.decode(url.substringBefore('?').trimEnd('/').substringAfterLast('/'), "UTF-8")
        } catch (_: Throwable) {
            return null
        }
        val words = slug.replace('-', ' ').replace(Regex("""\d+"""), " ")
            .split(Regex("""\s+""")).filter { it.length > 2 }
        val query = words.takeLast(5).joinToString(" ")
        if (query.isBlank()) return null

        val results = mirrorPage("$mirror/search?q=" + URLEncoder.encode(query, "UTF-8"))
            ?: return null
        val href = results.select("article.cinema-card, div.list-movie").firstOrNull()?.let { el ->
            el.selectFirst("a.cinema-poster")?.attr("href")
                ?: el.selectFirst("a.list-media")?.attr("href")
        } ?: return null
        val found = mirrorPage(href) ?: return null
        return found to href
    }

    private suspend fun parseMirror(doc: Document, url: String): LoadResponse? {
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val attrRows = doc.select("div.video-attr")
        fun attrValue(label: String): String? = attrRows
            .firstOrNull { it.selectFirst("div.attr")?.text()?.contains(label) == true }
            ?.selectFirst("div.text")?.text()?.trim()
        val year = attrValue("تاريخ الإصدار")
            ?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val duration = attrValue("مدة الفيديو")?.filter(Char::isDigit)?.toIntOrNull()
        val episodes = doc.select("div.episodes a[href]").mapNotNull { el ->
            val epUrl = el.attr("href").trim()
            if (epUrl.isEmpty()) return@mapNotNull null
            val epName = el.selectFirst("div.episode")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: el.text().trim()
            val epNum = el.selectFirst("div.name")?.text()?.trim()?.toIntOrNull()
                ?: Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epUrl) { name = epName; episode = epNum }
        }
        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.year = year
                this.plot = desc; this.duration = duration
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.year = year
                this.plot = desc
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load Links
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!mirrorMode) {
            val doc = ccPage(data)
            if (doc != null) {
                val players = LinkedHashSet<String>()
                doc.select("iframe[name=player_iframe], iframe[src*=video_player], iframe[data-src*=video_player]")
                    .forEach { f ->
                        val u = f.attr("data-src").ifBlank { f.attr("src") }.trim()
                        if (u.startsWith("http")) players.add(u)
                    }
                doc.select("ul.tabs-ul li[onclick], li[onclick*=video_player]").forEach { li ->
                    Regex("""(https?://[^'\"]*video_player\?player_token=[^'\"]+)""")
                        .find(li.attr("onclick"))
                        ?.groupValues?.get(1)?.trim()
                        ?.let { players.add(it) }
                }
                var found = false
                for (player in players) {
                    if (resolvePlayer(player, data, subtitleCallback, callback)) found = true
                }
                if (found) return true
            }
            mirrorMode = true
        }

        val (doc, referer) = mirrorDetail(toMirror(data)) ?: return false
        val servers = doc.select("button.btn-service[data-embed]")
        if (servers.isEmpty()) return false

        var found = false
        for (server in servers) {
            val id = server.attr("data-embed").trim()
            if (id.isEmpty()) continue
            val serverName = server.selectFirst("span.name")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: server.text().trim()
            val frame = try {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    app.post(
                        "$mirror/ajax/embed",
                        data = mapOf("id" to id),
                        referer = referer,
                        headers = mapOf("User-Agent" to USER_AGENT)
                    ).text
                }
            } catch (_: Throwable) {
                null
            } ?: continue
            val src = Regex("""src="([^"]+)"""").find(frame)?.groupValues?.get(1)?.trim()
            if (src.isNullOrEmpty() || !src.startsWith("http")) continue
            if (resolvePlayer(src, referer, subtitleCallback, callback, serverName)) found = true
        }
        return found
    }

    /**
     * Turns one player URL into stream links:
     * 1. the app's own extractors (fast, no WebView),
     * 2. the player's JSON API (works when the app has no extractor for it),
     * 3. the player page in a WebView, with the stream request caught.
     */
    private suspend fun resolvePlayer(
        playerUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        serverName: String = name
    ): Boolean {
        try {
            if (loadExtractor(playerUrl, referer, subtitleCallback, callback)) return true
        } catch (_: Throwable) {
        }
        if (resolveWithApi(playerUrl, referer, subtitleCallback, callback, serverName)) return true
        return resolveWithWebView(playerUrl, referer, callback, serverName)
    }

    /** Players like vidara.so answer POST /api/stream with the m3u8. */
    private suspend fun resolveWithApi(
        playerUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        serverName: String
    ): Boolean {
        val uri = try {
            URI(playerUrl)
        } catch (_: Throwable) {
            null
        } ?: return false
        val filecode = (uri.rawPath ?: "").trimEnd('/').substringAfterLast('/').trim()
        if (filecode.isEmpty()) return false

        val body = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                app.post(
                    "${uri.scheme}://${uri.host}/api/stream",
                    json = mapOf("filecode" to filecode, "device" to "web"),
                    referer = playerUrl,
                    headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json")
                ).text
            }
        } catch (_: Throwable) {
            null
        }
        val json = try {
            body?.let { JSONObject(it) }
        } catch (_: Throwable) {
            null
        }
        val stream = json?.optString("streaming_url")?.trim()
        if (stream.isNullOrBlank() || !stream.startsWith("http")) return false

        json.optJSONArray("subtitles")?.let { subtitles ->
            for (i in 0 until subtitles.length()) {
                val subtitle = subtitles.optJSONObject(i) ?: continue
                val file = subtitle.optString("file_path")
                if (!file.startsWith("http")) continue
                val language = subtitle.optString("language").ifBlank { "العربية" }
                subtitleCallback.invoke(newSubtitleFile(language, file))
            }
        }
        return emitStream(stream, serverName, referer, callback)
    }

    private suspend fun resolveWithWebView(
        playerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        serverName: String
    ): Boolean = try {
        val resolver = WebViewResolver(
            interceptUrl = Regex("""\.m3u8|\.mp4"""),
            userAgent = USER_AGENT,
            useOkhttp = false,
            timeout = REQUEST_TIMEOUT_MS + 10_000L,
            script = """
                (function() {
                    try {
                        ['.jw-icon-display','.play-button','.btn-play','.vjs-big-play-button','.pd-play']
                            .forEach(function(s){var e=document.querySelector(s);if(e){try{e.click();}catch(_){}}});
                        var v=document.querySelector('video');if(v){try{v.play();}catch(_){}}
                    } catch(_) {}
                })();
            """.trimIndent()
        )
        val videoUrl = resolver.resolveUsingWebView(playerUrl, referer = referer)
            .first?.url?.toString()

        when {
            videoUrl.isNullOrBlank() -> false
            videoUrl.contains(".m3u8", ignoreCase = true) ->
                emitStream(videoUrl, serverName, referer, callback)
            videoUrl.contains(".mp4", ignoreCase = true) -> {
                callback.invoke(
                    newExtractorLink(serverName, serverName, videoUrl, ExtractorLinkType.VIDEO) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                    }
                )
                true
            }
            else -> false
        }
    } catch (_: Throwable) {
        false
    }

    private suspend fun emitStream(
        stream: String,
        serverName: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val links = try {
            M3u8Helper.generateM3u8(serverName, stream, referer)
        } catch (_: Throwable) {
            emptyList()
        }
        if (links.isNotEmpty()) {
            links.forEach(callback)
            return true
        }
        callback.invoke(
            newExtractorLink(serverName, serverName, stream, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
