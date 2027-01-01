package com.avenra.app.data.remote.api

import com.google.gson.JsonParser
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class BackendWarmupMonitor(
    private val baseUrl: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val readyCheck: (suspend () -> Boolean)? = null,
    private val timeoutMs: Long = TIMEOUT_MS
) {
    private val cacheLock = Any()
    private var generation = 0L
    private var lastReadyAt: Long? = null

    fun invalidateReadyCache() = synchronized(cacheLock) {
        generation++
        lastReadyAt = null
    }

    suspend fun awaitReady(forceRefresh: Boolean = false): Boolean {
        currentCoroutineContext().ensureActive()
        val startedAt = clockMillis()
        val deadline = startedAt + timeoutMs
        synchronized(cacheLock) {
            if (!forceRefresh && lastReadyAt?.let { startedAt - it in 0L until CACHE_MS } == true) {
                return true
            }
        }

        return withTimeoutOrNull(deadline - clockMillis()) { pollUntilReady(deadline) } ?: false
    }

    private suspend fun pollUntilReady(deadline: Long): Boolean {
        while (clockMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val pollGeneration = synchronized(cacheLock) { generation }
            val ready = try {
                readyCheck?.invoke() ?: executeReadyRequest(deadline)
            } catch (e: IOException) {
                if (clockMillis() >= deadline) return false
                throw e
            }
            currentCoroutineContext().ensureActive()
            if (ready) {
                synchronized(cacheLock) {
                    val now = clockMillis()
                    if (now >= deadline) return false
                    if (generation == pollGeneration) {
                        lastReadyAt = now
                        return true
                    }
                }
            }
            val remaining = deadline - clockMillis()
            if (remaining <= 0L) return false
            sleeper(minOf(POLL_INTERVAL_MS, remaining))
        }
        return false
    }

    private suspend fun executeReadyRequest(deadline: Long): Boolean {
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(baseUrl.trimEnd('/') + "/ready").get().build()
            val call = client.newCall(request)
            val remainingMs = deadline - clockMillis()
            if (remainingMs <= 0) return@withContext false
            call.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // OkHttp invokes this on its dispatcher. Consume and close here so cancellation
                        // cannot move HTTP/2 stream cleanup onto the caller's (often Main) thread.
                        val result = try {
                            response.use {
                                val isHoldingPage = BontoHoldingPage.isHoldingPage(it)
                                val contentType = it.header("Content-Type") ?: it.body?.contentType()?.toString().orEmpty()
                                // /ready is small; peek reads a short JSON body completely, while
                                // capping a gateway HTML page at the same 8 KB detection limit.
                                // response.use still closes on OkHttp's callback thread.
                                val body = if (it.body == null) "" else it.peekBody(MAX_READY_BODY_BYTES).string()
                                if (it.code != 200 || isHoldingPage) {
                                    Result.success(false)
                                } else {
                                    Result.success(
                                        contentType.contains("application/json", ignoreCase = true) &&
                                            JsonParser.parseString(body).asJsonObject.get("status")?.asString == "ready"
                                    )
                                }
                            }
                        } catch (e: IOException) {
                            Result.failure(e)
                        } catch (e: CancellationException) {
                            Result.failure(e)
                        } catch (_: Exception) {
                            Result.success(false)
                        }
                        if (continuation.isActive) continuation.resumeWith(result)
                    }
                })
            }
        }
    }

    companion object {
        const val POLL_INTERVAL_MS = 4_000L
        const val TIMEOUT_MS = 90_000L
        const val CACHE_MS = 60_000L
        private const val MAX_READY_BODY_BYTES = 8L * 1024L
    }
}
