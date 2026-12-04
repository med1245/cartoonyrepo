package com.faselhd

import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.requestCreator
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.atomic.AtomicBoolean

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

    private val cfKiller = CloudflareKiller()

    // Cloudflare warm-up: solve the JS challenge exactly once and reuse the
    // clearance cookie for every subsequent request. Without this the main
    // page (10 sections loaded in parallel) spins up 10 WebView-based
    // challenge solvers at once → the home screen takes 30–60s to render.
    private val cfWarming = AtomicBoolean(false)
    @Volatile private var cfWarmed = false

    private suspend fun ensureCloudflareWarm() {
        if (cfWarmed) return
        if (cfWarming.compareAndSet(false, true)) {
            // We are the first to arrive; solve the challenge once.
            try {
                app.get(
                    mainUrl,
                    interceptor = cfKiller,
                    headers = mapOf("User-Agent" to USER_AGENT)
                )
                cfWarmed = true
            } catch (_: Exception) {
                // Let another request retry later.
                cfWarming.set(false)
            }
        }
        // If another coroutine is already warming, just proceed: our own
        // request still goes through the cfKiller interceptor and will pick
        // up the cached clearance cookie as soon as it is available.
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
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

    // ──────────────────────────────────────────────────────────────────────────
    // Cloudflare-aware HTTP GET
    // ──────────────────────────────────────────────────────────────────────────
    private suspend fun cfGet(url: String, referer: String? = null): Document {
        ensureCloudflareWarm()
        val h = mapOf("User-Agent" to USER_AGENT)
        // Always go through the cfKiller interceptor: it passes the response
        // through untouched when there is no challenge, and solves + caches
        // the clearance cookie when there is one. This avoids the previous
        // wasted first request that always returned the 403 challenge page.
        val response = app.get(url, referer = referer, interceptor = cfKiller, headers = h)
        val doc = response.document
        if (isCloudflareChallenge(doc)) {
            // Interceptor missed it (rare); solve again explicitly.
            return app.get(url, referer = referer, interceptor = cfKiller, headers = h).document
        }
        return doc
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
        val list = doc.select("div.postDiv, div.blockMovie").mapNotNull { it.toSearchResult() }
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
        ensureCloudflareWarm()
        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val doc = try {
            app.post(
                ajaxUrl,
                data = mapOf("action" to "dtc_live", "trsearch" to query),
                referer = mainUrl,
                interceptor = cfKiller,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "X-Requested-With" to "XMLHttpRequest"
                )
            ).document
        } catch (_: Exception) {
            return emptyList()
        }
        return doc.select("div.postDiv").mapNotNull { it.toSearchResult() }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Load (detail page)
    // ──────────────────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = cfGet(url)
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
        val doc = cfGet(data)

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

    private suspend fun resolveWithWebView(
        playerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            // Pre-warm Cloudflare and inject the solved clearance cookie into the
            // WebView's cookie store so the internal WebView is already authorised.
            try {
                app.get(
                    playerUrl, referer = referer, interceptor = cfKiller,
                    headers = mapOf("User-Agent" to USER_AGENT)
                )
            } catch (_: Exception) {}
            try {
                val cookieHeader = cfKiller.getCookieHeaders(playerUrl)["Cookie"] ?: ""
                if (cookieHeader.isNotBlank()) {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cookieHeader.split(";").forEach { kv ->
                        val part = kv.trim()
                        if (part.isNotEmpty()) cm.setCookie(playerUrl, part)
                    }
                    cm.flush()
                }
            } catch (_: Exception) {}

            val resolver = WebViewResolver(
                interceptUrl = Regex("""\.m3u8|\.mp4"""),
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
