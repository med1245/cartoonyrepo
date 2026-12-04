package com.faselhd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FaselHDXPlugin : Plugin() {
    override fun load(context: Context) {
        val api = FaselHDX()
        registerMainAPI(api)
        // Solve the Cloudflare challenge in the background now, so FaselHDX
        // opens its home page immediately instead of waiting for it.
        try {
            api.prewarm()
        } catch (_: Throwable) {
        }
    }
}
