package com.mahanoriginal.candlestream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CandleStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CandleStreamProvider())
    }
}
