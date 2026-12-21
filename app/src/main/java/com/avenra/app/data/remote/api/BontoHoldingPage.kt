package com.avenra.app.data.remote.api

import okhttp3.Response
import java.io.IOException

object BontoHoldingPage {
    fun isHoldingPage(response: Response): Boolean {
        val contentType = response.header("Content-Type") ?: response.body?.contentType()?.toString().orEmpty()
        if (!contentType.contains("text/html", ignoreCase = true)) return false
        return response.peekBody(8L * 1024L).string().contains("bonto.dev", ignoreCase = true)
    }
}

class BackendWarmingException(message: String = "Backend is starting") : IOException(message)
