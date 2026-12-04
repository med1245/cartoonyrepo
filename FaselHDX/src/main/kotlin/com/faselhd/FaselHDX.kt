package com.faselhd

import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.requestCreator
import okhttp3.Interceptor
import okhttp3.Request
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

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

    // The app kills the whole home page after 30 s; allow room for one
    // Cloudflare solve plus the parallel section requests.
    override val getMainPageTimeoutMs: Long? = 150_000L
    override val searchTimeoutMs: Long? = 120_000L
    override val loadTimeoutMs: Long? = 60_000L
    override val loadLinksTimeoutMs: Long? = 60_000L

    /*
     * faselhd.cc serves only its landing page (/) plainly: every listing
     * (/most_recent, /series, /movies, …), the search AJAX, the feeds and
     * the sitemaps answer with a Cloudflare "Just a moment..." managed
     * challenge, so the clearance cookie has to be obtained once from the
     * device's WebView.
     *
     * Instead of driving that WebView by hand, the app's own bypass is used
     * (CloudflareKiller). It is the same code in every CloudStream version,
     * it caches the clearance per host, reuses the WebView user agent that
     * obtained it and attaches both to every request. It is shared by all
     * requests here, and the first solve is serialised: CloudStream asks
     * every home section in parallel, and starting one WebView per section
     * is what used to hang the home page.
     *
     * When that solve fails, the challenge is tried once more in a WebView
     * that announces a current desktop Chrome: several Android TV WebViews
     * are rejected by Cloudflare as old browsers and only pass when their
     * user agent is modern. The cookie of that attempt is written back to
     * the app cookie jar, which is exactly where CloudflareKiller looks
     * for it. A failed solve is cached for a short while so a locked-out
     * device shows "no items" quickly instead of hanging the home page.
     *
     * Finally, the plugin warms the clearance as soon as the app loads the
     * plugins (see FaselHDXPlugin), so opening FaselHDX later shows the
     * home page without waiting for the challenge.
     */
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val cfInterceptor: Interceptor get() = cloudflareKiller
    private val cfLock = Mutex()
    private val cfScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cfJob: Deferred<Boolean>? = null
    @Volatile private var cfSolved = false
    @Volatile private var cfSolvedAt = 0L
    @Volatile private var cfFailedAt = 0L
    // A failed pre-warm must not create a "no items" window for the user.
    @Volatile private var cfQuiet = false

    companion object {
        private const val CF_TTL_MS = 20 * 60 * 1000L          // reuse a good clearance cookie
        private const val CF_FAIL_TTL_MS = 60 * 1000L           // do not loop on a failed solve
        private const val CF_SOLVE_TIMEOUT_MS = 30_000L         // WebView budget for one challenge
        private const val CF_SOLVE_WAIT_MS = 75_000L            // max wait for the shared solve
        private const val CF_POLL_MS = 5_000L                    // wait for the cookie to arrive
        private const val REQUEST_TIMEOUT_MS = 25_000L          // every plain HTTP request
        private const val PLAYER_VIEW_TIMEOUT_MS = 20_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
    }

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

    /**
     * Warms the Cloudflare clearance when the app loads the plugins, so the
     * first visit to FaselHDX does not pay for the challenge.
     */
    fun prewarm() {
        cfScope.launch {
            delay(3_000)
            cfQuiet = true
            try {
                ensureCf()
            } catch (_: Throwable) {
            } finally {
                cfQuiet = false
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Cloudflare clearance: solve once, reuse everywhere
    // ──────────────────────────────────────────────────────────────────────────

    private fun cfIsFresh(): Boolean =
        cfSolved && System.currentTimeMillis() - cfSolvedAt < CF_TTL_MS

    private fun cfRecentlyFailed(): Boolean =
        cfFailedAt > 0L && System.currentTimeMillis() - cfFailedAt < CF_FAIL_TTL_MS

    /**
     * cf_clearance cookie currently stored in this app's WebView cookie jar.
     * The jar survives app restarts, so a device that solved the challenge
     * once does not need a WebView again until the cookie expires.
     */
    private fun cookieFromJar(): String? {
        return try {
            CookieManager.getInstance()
                ?.getCookie(mainUrl)
                ?.takeIf { it.contains("cf_clearance") }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Waits (up to [CF_SOLVE_WAIT_MS]) for the single shared Cloudflare
     * solve. The solve runs in its own scope because the WebView call blocks
     * the thread it is called on; waiting for it inline is what used to
     * freeze the whole home page.
     * Returns true when a usable clearance cookie is available.
     */
    suspend fun ensureCf(): Boolean {
        if (cfIsFresh()) return true
        if (cfRecentlyFailed()) return false

        val job = try {
            cfLock.withLock {
                val running = cfJob
                if (running != null && running.isActive) {
                    running
                } else {
                    cfScope.async {
                        val solved = solveCf()
                        cfSolved = solved
                        if (solved) {
                            cfSolvedAt = System.currentTimeMillis()
                        } else if (!cfQuiet) {
                            cfFailedAt = System.currentTimeMillis()
                        }
                        solved
                    }.also { cfJob = it }
                }
            }
        } catch (_: Throwable) {
            return false
        }

        return try {
            withTimeoutOrNull(CF_SOLVE_WAIT_MS) { job.await() } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun solveCf(): Boolean {
        // The app's own bypass: WebView solve, clearance cached per host.
        if (warmUp()) return true
        // Android TV WebViews that Cloudflare rejects as old browsers.
        if (solveWithWebView(USER_AGENT)) return warmUp()
        return false
    }

    /** One request that lets CloudflareKiller solve and cache the clearance. */
    private suspend fun warmUp(): Boolean {
        val doc = try {
            withTimeoutOrNull(CF_SOLVE_TIMEOUT_MS + 15_000L) {
                app.get(
                    "$mainUrl/most_recent",
                    headers = cfHeaders(),
                    interceptor = cfInterceptor
                ).document
            }
        } catch (_: Throwable) {
            null
        }
        return doc != null && !isCloudflareChallenge(doc)
    }

    /**
     * Opens a hidden WebView on a listing page and lets the JS challenge
     * pass, then keeps the cf_clearance cookie from the WebView's own
     * requests (falling back to its cookie jar) in the app cookie jar.
     */
    private suspend fun solveWithWebView(userAgent: String?): Boolean {
        // A stale clearance from an earlier session must not make the
        // callback below report success before this challenge actually passed.
        val staleCookie = cookieFromJar()
        var freshCookie: String? = null
        try {
            WebViewResolver(
                // Never treat a matching URL as "done"; the callback decides.
                interceptUrl = Regex(".^"),
                // Fire the callback for every request the WebView makes.
                additionalUrls = listOf(Regex(".")),
                userAgent = userAgent,
                // OkHttp inside the WebView breaks Cloudflare's cookies.
                useOkhttp = false,
                timeout = CF_SOLVE_TIMEOUT_MS
            ).resolveUsingWebView("$mainUrl/most_recent") { request: Request ->
                // Reading the cookie from the intercepted request works even
                // when the device's cookie jar cannot be read back or syncs
                // late, which is common on TV boxes.
                request.header("Cookie")
                    ?.takeIf { it.contains("cf_clearance") }
                    ?.let {
                        freshCookie = it
                        true
                    } ?: false
            }
        } catch (_: Throwable) {
        }

        var cookie = freshCookie ?: cookieFromJar()?.takeIf { it != staleCookie }
        var waited = 0L
        while (cookie == null && waited < CF_POLL_MS) {
            delay(500)
            waited += 500
            cookie = freshCookie ?: cookieFromJar()?.takeIf { it != staleCookie }
        }
        if (cookie.isNullOrBlank()) return false

        // Keep the clearance for CloudflareKiller and the next app start.
        try {
            val manager = CookieManager.getInstance()
            manager.setCookie(mainUrl, cookie)
            manager.setCookie("https://faselhd.cc", cookie)
            manager.flush()
        } catch (_: Throwable) {
        }
        return true
    }

    private fun cfHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = HashMap<String, String>(extra)
        headers.putIfAbsent("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        headers.putIfAbsent("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        // The user agent and the clearance cookie are added by CloudflareKiller.
        return headers
    }

    private fun invalidateCf() {
        cfSolved = false
        cfSolvedAt = 0L
        cfFailedAt = System.currentTimeMillis()
    }

    private suspend fun fetchDocument(url: String, referer: String? = null): Document? {
        return try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                app.get(
                    url,
                    referer = referer,
                    headers = cfHeaders(),
                    interceptor = cfInterceptor
                ).document
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Plain request with the clearance cookie; when Cloudflare still
     * challenges it (cookie missing, expired, or the jar was not synced yet)
     * the challenge is solved and the request is retried once.
     */
    private suspend fun cfGet(url: String, referer: String? = null): Document? {
        var doc = fetchDocument(url, referer)
        if (doc != null && !isCloudflareChallenge(doc)) return doc

        if (!ensureCf()) return null

        doc = fetchDocument(url, referer)
        if (doc != null && !isCloudflareChallenge(doc)) return doc

        // The clearance we used is not accepted; force a new solve next time.
        invalidateCf()
        return null
    }

    private fun isCloudflareChallenge(doc: Document): Boolean {
        val title = doc.selectFirst("title")?.text().orEmpty()
        return title.contains("Just a moment", ignoreCase = true) ||
                title.contains("Attention Required", ignoreCase = true) ||
                doc.selectFirst("form#challenge-form, div#cf-challenge-stage, body#challenge-body") != null
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Main Page
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data.trimEnd('/')}/page/$page"
        val doc = cfGet(url)
        // Listing/category pages use div.postDiv; the home page uses div.blockMovie.
        val list = doc?.select("div.postDiv, div.blockMovie")?.mapNotNull { it.toSearchResult() }
            ?: emptyList()
        return newHomePageResponse(request.name, list)
    }

    private fun Element.toSearchResult(): SearchResponse? {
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

    // ──────────────────────────────────────────────────────────────────────────
    // Search – live search via WordPress admin-ajax (the /?s= route is 403)
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> {
        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val request: suspend () -> Document? = {
            try {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    app.post(
                        ajaxUrl,
                        data = mapOf("action" to "dtc_live", "trsearch" to query),
                        referer = mainUrl,
                        headers = cfHeaders(mapOf("X-Requested-With" to "XMLHttpRequest")),
                        interceptor = cfInterceptor
                    ).document
                }
            } catch (_: Throwable) {
                null
            }
        }

        var doc = request()
        if (doc == null || isCloudflareChallenge(doc)) {
            if (!ensureCf()) return emptyList()
            doc = request()
        }
        if (doc == null || isCloudflareChallenge(doc)) {
            invalidateCf()
            return emptyList()
        }
        return doc.select("div.postDiv").mapNotNull { it.toSearchResult() }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load (detail page)
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = cfGet(url) ?: return null
        val title = doc.selectFirst(".singleInfo .title, .singleInfo h1, div.title")
            ?.ownText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("title")?.text()
                ?.replace(" - فاصل إعلاني FaselHD", "")
                ?.replace(" - فاصل إعلاني", "")
                ?.trim() ?: ""
        val poster = doc.selectFirst("div.posterImg img")?.attr("src")?.trim()
        val desc   = doc.selectFirst("div.singleDesc p")?.text()
        val infoRows = doc.select("div#singleList div[class*=col-]")
        val year = infoRows.find { it.text().contains("سنة الإنتاج") }
            ?.text()?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val duration = infoRows.find { it.text().contains("مدة") }
            ?.text()?.substringAfter(":")?.trim()?.filter(Char::isDigit)?.toIntOrNull()
        val episodes = doc.select("div#epAll a").mapNotNull { el ->
            val epUrl = el.attr("href").trim().ifEmpty { return@mapNotNull null }
            val epTitle = el.text().trim()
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
    // The player (video_player?player_token=…) builds its jwplayer HLS playlist
    // from heavily obfuscated JS, so the only reliable way to get the master
    // .m3u8 is to let the page run inside a WebView and intercept the request.
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = cfGet(data) ?: return false

        // Collect every server (player) URL: the iframe plus each server tab.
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
            if (resolveWithWebView(playerUrl, data, callback)) anyFound = true
        }
        return anyFound
    }

    /**
     * The player host can have its own Cloudflare protection, so only touch
     * CloudflareKiller when a cheap probe actually hits a challenge. This keeps
     * the old behaviour without a second blocking WebView on every title.
     */
    private suspend fun warmPlayerHost(playerUrl: String, referer: String) {
        val probe = fetchDocument(playerUrl, referer)
        if (probe == null || !isCloudflareChallenge(probe)) return
        try {
            WebViewResolver(
                interceptUrl = Regex(".^"),
                additionalUrls = listOf(Regex(".")),
                userAgent = null,
                useOkhttp = false,
                timeout = PLAYER_VIEW_TIMEOUT_MS
            ).resolveUsingWebView(playerUrl, referer = referer)
        } catch (_: Throwable) {
        }
    }

    private suspend fun resolveWithWebView(
        playerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            warmPlayerHost(playerUrl, referer)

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
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
                )
            ).first?.url?.toString()

            when {
                videoUrl.isNullOrBlank() -> false
                videoUrl.contains(".m3u8", ignoreCase = true) -> {
                    M3u8Helper.generateM3u8(name, videoUrl, referer = mainUrl).forEach(callback)
                    true
                }
                videoUrl.contains(".mp4", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(name, "$name MP4", videoUrl, ExtractorLinkType.VIDEO) {
                            this.referer = mainUrl
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    true
                }
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }
}
