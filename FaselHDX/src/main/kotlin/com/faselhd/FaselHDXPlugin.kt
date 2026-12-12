package com.faselhd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FaselHDXPlugin : Plugin() {
    override fun load(context: Context) {
        appContext = context.applicationContext ?: context
        registerMainAPI(FaselHDX())
    }

    companion object {
        // App context kept for the hidden WebView that loads faselhd.cc pages.
        @Volatile
        var appContext: Context? = null
            private set
    }
}
