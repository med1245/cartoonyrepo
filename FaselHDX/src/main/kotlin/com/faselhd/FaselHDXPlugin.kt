package com.faselhd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FaselHDXPlugin : Plugin() {
    override fun load(context: Context) {
        val api = FaselHDX()
        registerMainAPI(api)
        // Warm the Cloudflare clearance while the user is still in the app,
        // so opening FaselHDX shows its home page at once. A failure here is
        // ignored: the first page request solves it again.
        try {
            api.prewarm()
        } catch (_: Throwable) {
        }
    }
}
