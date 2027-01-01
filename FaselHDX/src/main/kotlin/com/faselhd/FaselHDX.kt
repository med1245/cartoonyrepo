package com.faselhd

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlin.coroutines.resume

/**
 * FaselHDX – faselhd.cc.
 *
 * The site is behind a Cloudflare "Just a moment..." challenge on every page.
 * The challenge needs a browser that runs JavaScript, so the pages are read
 * through a hidden WebView instead of a plain HTTP client:
 *
 *  1. A cheap plain request is tried first. When Cloudflare lets it through
 *     (a device whose IP already has a clearance cookie), it is fast.
 *  2. When the plain request gets the challenge page, the same URL is loaded
 *     in one hidden WebView, the challenge passes by itself, and the finished
 *     page HTML is read back with JavaScript (document.documentElement).
 *     This is the request that Cloudflare actually accepts, so there is no
 *     cookie reuse, no user agent match and no TLS fingerprint problem.
 *  3. Only one WebView exists and one page loads at a time (Mutex), because
 *     CloudStream asks for all home sections at once and a WebView must be
 *     used on the main thread.
 *
 * Player links: the player page has the stream URLs (master + each quality) in
 * its HTML. It is read through the same hidden WebView, and each URL is given
 * to the player with the same headers the site's own player sends (browser
 * User-Agent, Referer and Origin). A WebView that catches the .m3u8 request is
 * kept as a fallback when the page has no stream URL in its HTML.
 */
class FaselHDX : MainAPI() {
    override var mainUrl = "https://www.faselhd.cc"
    override var name = "FaselHDX"
    override val usesWebView = true
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    // One WebView page load per home section, so the app needs a wide budget.
    override val getMainPageTimeoutMs: Long? = 150_000L
    override val searchTimeoutMs: Long? = 90_000L
    override val loadTimeoutMs: Long? = 70_000L
    override val loadLinksTimeoutMs: Long? = 120_000L

    companion object {
        private const val HTTP_TIMEOUT_MS = 15_000L      // cheap plain request
        private const val WEB_TIMEOUT_MS = 50_000L       // hidden WebView page, slow TV boxes need time
        private const val PLAYER_VIEW_TIMEOUT_MS = 25_000L
        private const val HTML_TTL_MS = 5 * 60 * 1000L
        private const val STREAM_REFERER = "https://www.faselhd.cc/"
        private const val STREAM_ORIGIN = "https://www.faselhd.cc"

        // Home sections, detail pages and recommendations repeat URLs.
        private val htmlCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
    }

    @Volatile private var cfUserAgent: String = USER_AGENT

    override val mainPage = mainPageOf(
        "$mainUrl/most_recent"   to "المضاف حديثاَ",
        "$mainUrl/series"        to "مسلسلات",
        "$mainUrl/movies"        to "أفلام",
        "$mainUrl/asian-series"  to "مسلسلات آسيوية",
        "$mainUrl/anime"         to "الأنمي",
        "$mainUrl/tvshows"       to "البرامج التلفزيونية",
        "$mainUrl/dubbed-movies" to "أفلام مدبلجة",
        "$mainUrl/hindi"         to "أفلام هندية",
        "$mainUrl/asian-movies"  to "أفلام آسيوية",
        "$mainUrl/anime-movies"  to "أفلام أنمي",
    )

    // ──────────────────────────────────────────────────────────────────────────
    // Reading faselhd.cc
    // ──────────────────────────────────────────────────────────────────────────

    private fun cookies(): String? = try {
        CookieManager.getInstance()?.getCookie(mainUrl)
    } catch (_: Throwable) {
        null
    }

    private fun headers(url: String, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = HashMap<String, String>(extra)
        headers["User-Agent"] = cfUserAgent.ifBlank { USER_AGENT }
        headers.putIfAbsent("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        headers.putIfAbsent("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        // cf_clearance is scoped to faselhd.cc; never leak it to player hosts.
        if (url.contains("faselhd.cc", ignoreCase = true)) {
            cookies()?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        }
        return headers
    }

    private suspend fun plainDocument(url: String, referer: String? = null): Document? {
        return try {
            withTimeoutOrNull(HTTP_TIMEOUT_MS) {
                app.get(url, referer = referer, headers = headers(url)).document
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isCloudflareChallenge(doc: Document): Boolean {
        val title = doc.selectFirst("title")?.text().orEmpty()
        return title.contains("Just a moment", ignoreCase = true) ||
                title.contains("Attention Required", ignoreCase = true) ||
                doc.selectFirst("form#challenge-form, div#cf-challenge-stage, body#challenge-body") != null
    }

    /** HTML of [url], or null when the page could not be read. */
    private suspend fun webHtml(
        url: String,
        referer: String? = null,
        postBody: String? = null,
        useCache: Boolean = true,
        navigate: Boolean = false
    ): String? {
        if (postBody == null && useCache) {
            val cached = htmlCache[url]
            if (cached != null && System.currentTimeMillis() - cached.first < HTML_TTL_MS) {
                return cached.second
            }
        }
        val context = FaselHDXPlugin.appContext ?: return null
        return try {
            val html = if (postBody == null && navigate) {
                SiteWeb.loadPage(context, url, referer, WEB_TIMEOUT_MS)
            } else {
                SiteWeb.load(context, url, referer, WEB_TIMEOUT_MS, postBody)
            }
            html?.also { value ->
                cfUserAgent = SiteWeb.userAgent.ifBlank { cfUserAgent }
                if (postBody == null && useCache) htmlCache[url] = System.currentTimeMillis() to value
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Page as a Jsoup document: plain request when Cloudflare allows it,
     * otherwise the HTML that the hidden WebView finished rendering.
     * Player pages carry short-lived tokens, so they are read fresh.
     */
    private suspend fun getDocument(
        url: String,
        referer: String? = null,
        useCache: Boolean = true
    ): Document? {
        // Once the hidden browser has solved the challenge, let it do the work.
        if (!SiteWeb.pageOpen) {
            plainDocument(url, referer)?.let { if (!isCloudflareChallenge(it)) return it }
        }
        val html = webHtml(url, referer, useCache = useCache) ?: return null
        return try {
            Jsoup.parse(html, url)
        } catch (_: Throwable) {
            null
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Main Page
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data.trimEnd('/')}/page/$page"
        val doc = getDocument(url)
        // Listing/category pages use div.postDiv; the home page uses div.blockMovie.
        val list = doc?.select("div.postDiv, div.blockMovie")?.mapNotNull { it.toSearchResult() }
            ?: emptyList()
        return newHomePageResponse(request.name, list)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("a")?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        // The site puts its own promo card first; it is not a title.
        if (href.contains("faselplus", ignoreCase = true)) return null
        val title = clean(selectFirst("div.h1, div.h5, .h1, .h5")?.text())
            .takeIf { it.isNotEmpty() } ?: return null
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

    // ──────────────────────────────────────────────────────────────────────────
    // Search – the normal /?s= result page
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> {
        // The site's own search (the AJAX endpoint the header search box uses)
        // finds more titles than the /?s= page, which returns a short excerpt.
        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val body = "action=dtc_live&trsearch=" + urlEncode(query)
        val ajaxHeaders = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "X-Requested-With" to "XMLHttpRequest"
        )

        // Fast path: a plain request works once the device holds a clearance cookie.
        val plain = try {
            withTimeoutOrNull(HTTP_TIMEOUT_MS) {
                app.post(
                    ajaxUrl,
                    data = mapOf("action" to "dtc_live", "trsearch" to query),
                    referer = mainUrl,
                    headers = headers(ajaxUrl, ajaxHeaders)
                ).document
            }
        } catch (_: Throwable) {
            null
        }
        plain?.select("div.postDiv")?.mapNotNull { it.toSearchResult() }
            ?.takeIf { it.isNotEmpty() }?.let { return it }

        // Same endpoint, but sent from inside the hidden browser page.
        val ajaxHtml = try {
            webHtml(ajaxUrl, mainUrl, body)
        } catch (_: Throwable) {
            null
        }
        if (!ajaxHtml.isNullOrBlank()) {
            val hits = Jsoup.parse(ajaxHtml, mainUrl)
                .select("div.postDiv").mapNotNull { it.toSearchResult() }
            if (hits.isNotEmpty()) return hits
        }

        // Last resort: the normal /?s= result page.
        val doc = getDocument("$mainUrl/?s=${urlEncode(query)}") ?: return emptyList()
        return doc.select("div.postDiv, div.blockMovie").mapNotNull { it.toSearchResult() }
    }

    private fun urlEncode(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (_: Throwable) {
        value
    }

    /** Removes the invisible direction marks some titles carry. */
    private fun clean(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text.replace(
            Regex("[\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF]"),
            ""
        ).trim()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load (detail page)
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = getDocument(url) ?: return null
        val title = clean(doc.selectFirst(".singleInfo .title, .singleInfo h1, div.title")?.ownText())
            .takeIf { it.isNotEmpty() }
            ?: clean(
                doc.selectFirst("title")?.text()
                    ?.replace(" - فاصل إعلاني FaselHD", "")
                    ?.replace(" - فاصل إعلاني", "")
            )
        val poster = doc.selectFirst("div.posterImg img")?.attr("src")?.trim()
        val desc   = doc.selectFirst("div.singleDesc p")?.text()
        val infoRows = doc.select("div#singleList div[class*=col-]")
        val year = infoRows.find { it.text().contains("سنة الإنتاج") }
            ?.text()?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val duration = infoRows.find { it.text().contains("مدة") }
            ?.text()?.substringAfter(":")?.trim()?.filter(Char::isDigit)?.toIntOrNull()
        val episodes = doc.select("div#epAll a").mapNotNull { el ->
            val epUrl = el.attr("href").trim().ifEmpty { return@mapNotNull null }
            val epTitle = clean(el.text()).ifEmpty { "حلقة" }
            val epNum = Regex("""الحلقة\s*(\d+)""").find(epTitle)
                ?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epUrl) { name = epTitle; episode = epNum }
        }
        val recommendations = doc.select("div.postDiv").mapNotNull { it.toSearchResult() }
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

    // ──────────────────────────────────────────────────────────────────────────
    // Load Links
    // The player page (video_player?player_token=…) has the master .m3u8 and
    // one .m3u8 per quality in its HTML (button data-url attributes). It is
    // read through the hidden WebView, and every URL is sent to the player
    // with the headers the site's own player sends. The .m3u8 is caught in a
    // WebView as a fallback when the HTML has no stream URL.
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Fresh page: its player token and stream links are short-lived.
        val doc = getDocument(data, useCache = false) ?: return false

        val playerUrls = LinkedHashSet<String>()
        doc.select("iframe[name=player_iframe], iframe[src*=video_player], iframe[data-src*=video_player]")
            .forEach { f ->
                val u = f.attr("data-src").ifBlank { f.attr("src") }.trim()
                if (u.startsWith("http")) playerUrls.add(u)
            }
        doc.select("ul.tabs-ul li[onclick], li[onclick*=video_player]").forEach { li ->
            Regex("""(https?://[^'"]*video_player\?player_token=[^'"]+)""")
                .find(li.attr("onclick"))
                ?.groupValues?.get(1)?.trim()
                ?.let { playerUrls.add(it) }
        }
        if (playerUrls.isEmpty()) return false

        var anyFound = false
        for (playerUrl in playerUrls) {
            if (resolvePlayerPage(playerUrl, data, callback)) {
                anyFound = true
                break
            }
        }
        if (!anyFound) {
            for (playerUrl in playerUrls) {
                if (resolveWithWebView(playerUrl, data, callback)) {
                    anyFound = true
                    break
                }
            }
        }
        return anyFound
    }

    /** Headers the site's own player sends to the stream CDN. */
    private fun streamHeaders(): Map<String, String> = mapOf(
        "User-Agent" to cfUserAgent.ifBlank { USER_AGENT },
        "Origin" to STREAM_ORIGIN,
        "Accept" to "*/*",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8"
    )

    private fun streamQuality(label: String, url: String): Int {
        val l = label.lowercase()
        Regex("""(\d{3,4})\s*p""").find(l)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { return it }
        Regex("""(?:hd|sd)(\d{3,4})""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return Qualities.Unknown.value
    }

    /** Stream URL + quality label pairs found in the player page HTML. */
    private fun parsePlayerStreams(html: String): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        // Quality buttons: <button class="hd_btn" data-url="...m3u8">1080p</button>
        Regex(
            "data-url\\s*=\\s*[\"'](https?://[^\"']+\\.(?:m3u8|mp4)[^\"']*)[\"'][^>]*>([^<]*)<",
            RegexOption.IGNORE_CASE
        ).findAll(html).forEach { m ->
            val url = m.groupValues[1].trim()
            if (url.isNotEmpty()) out.putIfAbsent(url, clean(m.groupValues[2]).lowercase())
        }
        // Any other direct stream URL in the player setup script.
        Regex("https?://[^\"'\\s<>\\\\]+\\.(?:m3u8|mp4)(?:\\?[^\"'\\s<>\\\\]*)?")
            .findAll(html).forEach { m ->
                val url = m.value.trim().trimEnd('\\', ',')
                if (url.isNotEmpty()) out.putIfAbsent(url, "")
            }
        return out.entries.map { it.key to it.value }
    }

    /**
     * Reads the player page and gives the stream URLs to the player.
     *
     * The player page builds its quality buttons (auto / 1080p / 720p / 360p)
     * with JavaScript, so the page must be opened as a page in the hidden
     * WebView, not fetched as an XHR (an XHR reply has no button URLs).
     * The "auto" button is the master playlist: it is the one link that stays
     * valid and gives every quality, so it is used alone when it is present.
     * The single-quality URLs stop working after the master is read.
     */
    private suspend fun resolvePlayerPage(
        playerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = webHtml(playerUrl, referer, useCache = false, navigate = true) ?: return false
        val streams = parsePlayerStreams(html)
        if (streams.isEmpty()) return false
        val masters = streams.filter { (url, label) ->
            label == "auto" || url.contains("master.m3u8", ignoreCase = true)
        }
        val chosen = masters.ifEmpty { streams }
        chosen.forEach { (url, label) ->
            val isM3u8 = url.contains(".m3u8", ignoreCase = true)
            callback.invoke(
                newExtractorLink(
                    name,
                    if (label.isEmpty() || label == "auto") "$name Auto" else "$name $label",
                    url,
                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = STREAM_REFERER
                    this.headers = streamHeaders()
                    this.quality = streamQuality(label, url)
                }
            )
        }
        return true
    }

    /** Fallback: catches the first .m3u8/.mp4 request the player page makes. */
    private suspend fun resolveWithWebView(
        playerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""\.m3u8|\.mp4"""),
                userAgent = null,
                // OkHttp breaks Cloudflare's cookie handling inside the WebView.
                useOkhttp = false,
                timeout = PLAYER_VIEW_TIMEOUT_MS,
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
            val videoUrl = resolver.resolveUsingWebView(
                requestCreator(
                    "GET", playerUrl,
                    headers = mapOf(
                        "User-Agent" to (cfUserAgent.ifBlank { USER_AGENT }),
                        "Referer" to referer
                    )
                )
            ).first?.url?.toString()

            val isM3u8 = videoUrl?.contains(".m3u8", ignoreCase = true) == true
            val isMp4 = videoUrl?.contains(".mp4", ignoreCase = true) == true
            if (videoUrl.isNullOrBlank() || (!isM3u8 && !isMp4)) return false
            callback.invoke(
                newExtractorLink(
                    name,
                    if (isM3u8) "$name Auto" else "$name MP4",
                    videoUrl,
                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = STREAM_REFERER
                    this.headers = streamHeaders()
                    this.quality = streamQuality("", videoUrl)
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * One hidden WebView that is reused for every faselhd.cc page.
 *
 * Cloudflare gives a clearance cookie to the browser that solved the
 * challenge, so keeping one WebView keeps that clearance: later pages load
 * directly. The WebView and all its calls stay on the main thread.
 *
 * Images, fonts and media are blocked because only the DOM is needed. This
 * keeps the page small and fast on low-power Android TV boxes, where a full
 * page can take longer than the timeout and never finish.
 */
internal object SiteWeb {
    private val mutex = Mutex()

    @Volatile private var view: WebView? = null
    @Volatile var userAgent: String = ""

    /** True once one faselhd.cc page is open, so later pages can be fetched in it. */
    @Volatile private var anchorReady = false

    /** True when a real page is open in the hidden browser. */
    val pageOpen: Boolean get() = anchorReady

    /**
     * Null until the first in-page XHR is tested. False when the WebView cannot
     * run the XHR (then later pages load as normal pages, like v37).
     */
    @Volatile private var xhrWorks: Boolean? = null

    private const val ANCHOR_URL = "https://www.faselhd.cc/"

    // Titles that only a Cloudflare challenge page has.
    private val CHALLENGE_TITLES = listOf(
        "just a moment", "attention required", "checking your browser",
        "ddos protection"
    )

    /**
     * HTML of [url]. With [postBody] the URL is called as a POST and the
     * response text is returned (the site's AJAX search).
     */
    suspend fun load(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long,
        postBody: String? = null
    ): String? = mutex.withLock {
        try {
            withContext(Dispatchers.Main) { loadOnMain(context, url, referer, timeoutMs, postBody) }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun loadOnMain(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long,
        postBody: String?
    ): String? {
        val webView = try {
            view ?: create(context).also { view = it }
        } catch (_: Throwable) {
            return null
        }

        // A POST has no page to show, so it needs one open page first.
        if (postBody != null) {
            if (!anchorReady && openAnchor(webView) == null) return null
            return xhr(webView, url, postBody, referer, minOf(timeoutMs, XHR_TIMEOUT_MS))
        }

        return loadOnMainInternal(webView, url, referer, timeoutMs, postBody, false)
    }

    /**
     * Loads [url] as a page (no XHR) and returns its finished HTML. Used for
     * the player page, whose stream buttons are built by JavaScript.
     */
    suspend fun loadPage(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long
    ): String? = mutex.withLock {
        try {
            withContext(Dispatchers.Main) {
                val webView = try {
                    view ?: create(context).also { view = it }
                } catch (_: Throwable) {
                    return@withContext null
                }
                loadOnMainInternal(webView, url, referer, timeoutMs, null, true)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun loadOnMainInternal(
        webView: WebView,
        url: String,
        referer: String?,
        timeoutMs: Long,
        postBody: String?,
        forceNavigate: Boolean
    ): String? {
        // Every later page comes out of the open page: no new page load, so a
        // slow TV box does not have to render ten pages for the home screen.
        if (!forceNavigate && postBody == null && anchorReady && xhrWorks != false) {
            val html = xhr(webView, url, null, referer, minOf(timeoutMs, XHR_TIMEOUT_MS))
            if (looksLikePage(html)) {
                xhrWorks = true
                return html
            }
            // XHR did not give a page: go back to loading the page itself.
            xhrWorks = false
        }

        val html = navigateAndRead(webView, url, referer, timeoutMs, forceNavigate)
        if (html != null) {
            anchorReady = true
            return html
        }
        // The page did not finish (stuck challenge or slow load): drop the
        // WebView so the next request starts with a clean browser.
        reset(webView)
        return null
    }

    /** Throws away the WebView; must run on the main thread. */
    private fun reset(webView: WebView) {
        anchorReady = false
        if (view === webView) view = null
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
    }

    private suspend fun openAnchor(webView: WebView): String? =
        navigateAndRead(webView, ANCHOR_URL, null, WEB_NAV_TIMEOUT_MS)?.also { anchorReady = true }

    /**
     * Runs an XHR on the open page and returns its text.
     * XHR is used instead of fetch because old TV WebViews have no fetch.
     * The reply is read back by polling with evaluateJavascript, the same
     * call that reads the page HTML, so no JavaScript bridge is needed.
     */
    private suspend fun xhr(
        webView: WebView,
        url: String,
        postBody: String?,
        referer: String?,
        timeoutMs: Long
    ): String? {
        val token = "q" + System.nanoTime().toString()
        val qToken = org.json.JSONObject.quote(token)
        val method = if (postBody == null) "GET" else "POST"
        val script = buildString {
            append("(function(){var s=window.__csX=window.__csX||{};s[")
            append(qToken).append("]={d:false,t:''};")
            append("try{var x=new XMLHttpRequest();x.open(")
            append(org.json.JSONObject.quote(method)).append(",")
            append(org.json.JSONObject.quote(url)).append(",true);")
            append("x.withCredentials=true;")
            append("x.setRequestHeader('X-Requested-With','XMLHttpRequest');")
            if (postBody != null) {
                append("x.setRequestHeader('Content-Type','application/x-www-form-urlencoded; charset=UTF-8');")
            }
            append("x.onload=function(){var ok=(x.status>=200&&x.status<400);s[")
            append(qToken).append("]={d:true,t:ok?(x.responseText||''):''};};")
            append("x.onerror=function(){s[").append(qToken).append("]={d:true,t:''};};")
            append("x.send(")
            append(if (postBody == null) "null" else org.json.JSONObject.quote(postBody))
            append(");}catch(e){s[").append(qToken).append("]={d:true,t:''};}}})();")
        }
        try {
            webView.evaluateJavascript(script, null)
        } catch (_: Throwable) {
            return null
        }
        val poll = "(function(){try{var s=window.__csX;if(!s)return null;" +
                "var q=s[$qToken];if(!q||!q.d)return null;" +
                "var r=q.t||'';q.d=false;q.t='';return r;}catch(e){return null}})()"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val value = evalJs(webView, poll)
            if (value != null) return value.takeIf { it.isNotBlank() }
            delay(250)
        }
        return null
    }

    /** Same page URL, ignoring a trailing slash. */
    private fun sameUrl(a: String?, b: String): Boolean {
        if (a.isNullOrBlank()) return false
        return a.trimEnd('/').equals(b.trimEnd('/'), ignoreCase = true)
    }

    // A stream button that the player page made: <button class="hd_btn" data-url="https://...m3u8">
    private val STREAM_BUTTON_RE =
        Regex("""data-url\s*=\s*["']https?://[^"']+\.(?:m3u8|mp4)""", RegexOption.IGNORE_CASE)

    /**
     * Loads [url] as a page and returns the finished HTML.
     * With [needStreamButtons] the HTML is only accepted once the player's
     * stream buttons exist, because its script builds them after the load.
     */
    private suspend fun navigateAndRead(
        webView: WebView,
        url: String,
        referer: String?,
        timeoutMs: Long,
        needStreamButtons: Boolean = false
    ): String? {

        val failed = CompletableDeferred<Unit>()
        val firstPageDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val pageStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        val oldUrl = try {
            webView.url
        } catch (_: Throwable) {
            null
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, u: String?, favicon: android.graphics.Bitmap?) {
                if (sameUrl(u, url)) pageStarted.set(true)
            }

            override fun onPageFinished(v: WebView, u: String) {
                // A finish event for the page that was open before must not count.
                if (pageStarted.get() || sameUrl(u, url) || (oldUrl != null && !sameUrl(u, oldUrl))) {
                    firstPageDone.set(true)
                }
            }

            override fun onReceivedError(
                v: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                // Only a main frame error means the page itself failed.
                if (request.isForMainFrame && !firstPageDone.get()) failed.complete(Unit)
            }
        }

        val extra = HashMap<String, String>()
        if (!referer.isNullOrBlank()) extra["Referer"] = referer
        try {
            webView.loadUrl(url, extra)
        } catch (_: Throwable) {
            return null
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // Wait for the new page to finish loading. Reading before that gives
            // the previous page, which made every home section show the same items.
            if (firstPageDone.get()) {
                val current = try {
                    webView.url
                } catch (_: Throwable) {
                    null
                }
                // Accept a redirect (Cloudflare may send the browser elsewhere),
                // but never the old page.
                val movedOn = current == null || sameUrl(current, url) ||
                        oldUrl == null || !sameUrl(current, oldUrl)
                if (movedOn) {
                    val html = readHtml(webView)
                    if (html != null && looksLikePage(html) &&
                        (!needStreamButtons || STREAM_BUTTON_RE.containsMatchIn(html))
                    ) {
                        userAgent = try {
                            webView.settings.userAgentString.orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        try {
                            CookieManager.getInstance().flush()
                        } catch (_: Throwable) {
                        }
                        return html
                    }
                }
            }
            if (failed.isCompleted) return null
            delay(500)
        }
        return null
    }

    private const val XHR_TIMEOUT_MS = 12_000L
    private const val WEB_NAV_TIMEOUT_MS = 45_000L

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(context: Context): WebView {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        } catch (_: Throwable) {
        }
        return webView
    }

    /**
     * Runs a JS expression and returns its string result.
     * The JS callback is time-boxed because some TV WebViews never answer it.
     */
    private suspend fun evalJs(webView: WebView, script: String): String? =
        withTimeoutOrNull(3000) {
            suspendCancellableCoroutine { cont ->
                try {
                    webView.evaluateJavascript(script) { value ->
                        cont.resume(unquote(value))
                    }
                } catch (_: Throwable) {
                    cont.resume(null)
                }
            }
        }

    /**
     * The finished page HTML, or null while the challenge/loading page is up.
     */
    private suspend fun readHtml(webView: WebView): String? =
        evalJs(
            webView,
            "(function(){try{return document.documentElement.outerHTML||''}catch(e){return ''}})()"
        )

    private fun unquote(value: String?): String? {
        if (value.isNullOrBlank() || value == "null") return null
        return try {
            org.json.JSONTokener(value).nextValue() as? String
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * True for a finished faselhd.cc page, false while the Cloudflare
     * challenge or an empty page is up.
     *
     * Only the title and the challenge form are checked: normal pages can
     * carry Cloudflare's own script, and some pages (the player) have none of
     * the site's card classes, so neither can be used to reject a page.
     */
    private fun looksLikePage(html: String?): Boolean {
        if (html == null || html.length < 800) return false
        if (!html.contains("<body", ignoreCase = true)) return false
        val title = Regex("(?is)<title[^>]*>(.*?)</title>")
            .find(html)?.groupValues?.get(1).orEmpty().lowercase()
        if (CHALLENGE_TITLES.any { title.contains(it) }) return false
        val lower = html.lowercase()
        // Markup that only the Cloudflare challenge page has.
        if (lower.contains("id=\"challenge-form") ||
            lower.contains("id=\"challenge-stage") ||
            lower.contains("id=\"challenge-body") ||
            lower.contains("id=\"cf-chl-widget")
        ) return false
        return true
    }
}
