package com.avenra.app.data.remote.api

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import okhttp3.Interceptor
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * OkHttp interceptor that retries transient startup failures on safe (GET/HEAD) requests
 * during backend cold starts (e.g., sleeping free-tier host) using bounded exponential backoff.
 */
class TransientRetryInterceptor(
    private val maxRetries: Int = 2,
    private val initialDelayMs: Long = 1000L,
    private val backoffMultiplier: Double = 2.0,
    private val onWarming: () -> Unit = {},
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        // Mark POSTs before OkHttp's internal recovery, 408 and Retry-After follow-ups.
        val request = if (original.method == "POST") {
            original.newBuilder().post(OneShotBody(requireNotNull(original.body))).build()
        } else original
        val safe = isSafeRequestMethod(request.method)

        var attempt = 0
        var currentDelayMs = initialDelayMs

        while (true) {
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }

            try {
                val response = chain.proceed(request)
                val kind = try {
                    classify(response)
                } catch (e: IOException) {
                    response.close()
                    throw e
                }
                if (kind == ResponseKind.API_ERROR) return response
                val warming = kind == ResponseKind.STARTING
                if (warming) onWarming()
                if (safe && attempt < maxRetries && (warming || isTransientStatusCode(response.code))) {
                    response.close()
                    attempt++
                    sleepBackoff(chain, currentDelayMs)
                    currentDelayMs = (currentDelayMs * backoffMultiplier).toLong()
                    continue
                }
                if (warming) {
                    response.close()
                    throw BackendWarmingException()
                }
                return response
            } catch (e: IOException) {
                val isTransient = isTransientException(e)
                val isCanceled = chain.call().isCanceled()

                if (!safe || isCanceled || !isTransient || attempt >= maxRetries) {
                    throw e
                }

                attempt++
                sleepBackoff(chain, currentDelayMs)
                currentDelayMs = (currentDelayMs * backoffMultiplier).toLong()
            }
        }
    }

    private fun isSafeRequestMethod(method: String): Boolean {
        return method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)
    }

    private fun isTransientStatusCode(code: Int): Boolean {
        return code == 408 || code == 502 || code == 503 || code == 504
    }

    private enum class ResponseKind { STARTING, API_ERROR, OTHER }

    private fun classify(response: Response): ResponseKind {
        if (BontoHoldingPage.isHoldingPage(response)) return ResponseKind.STARTING
        if (!isTransientStatusCode(response.code) || response.body?.contentType()?.subtype != "json") {
            return ResponseKind.OTHER
        }

        // Avenra also uses 503 for storage failures. Preserve the original error for Retrofit.
        val body = response.peekBody(8192L).string()
        val json = try {
            JsonParser.parseString(body)
        } catch (_: JsonParseException) {
            return ResponseKind.OTHER
        }
        if (!json.isJsonObject) return ResponseKind.OTHER
        val envelope = json.asJsonObject
        val status = envelope.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        return when {
            status == "error" || envelope.has("code") -> ResponseKind.API_ERROR
            status == "starting" && response.code != 408 && !envelope.has("message") -> ResponseKind.STARTING
            else -> ResponseKind.OTHER
        }
    }

    private class OneShotBody(private val delegate: RequestBody) : RequestBody() {
        override fun isOneShot() = true
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
    }

    private fun isTransientException(e: IOException): Boolean {
        return e is SocketTimeoutException ||
                e is ConnectException ||
                e.message?.contains("unexpected end of stream", ignoreCase = true) == true ||
                e.message?.contains("connection reset", ignoreCase = true) == true
    }

    private fun sleepBackoff(chain: Interceptor.Chain, delayMs: Long) {
        if (delayMs <= 0L) return
        if (chain.call().isCanceled()) {
            throw IOException("Canceled")
        }
        try {
            sleeper(delayMs)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted during retry backoff", ie)
        }
        if (chain.call().isCanceled()) {
            throw IOException("Canceled")
        }
    }
}
