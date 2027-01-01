package com.avenra.app.data.remote.api

import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.repository.AuthRepository
import com.avenra.app.data.repository.CheckoutRepository
import com.avenra.app.data.repository.HomeRepository
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.ShippingAddress
import com.avenra.app.domain.model.UserProfile
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@OptIn(ExperimentalCoroutinesApi::class)
class BackendColdStartTest {
    private val request = Request.Builder().url("https://avenra-api.bonto.run/v1/home").build()

    private fun response(code: Int, type: String, body: String): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
        .header("Content-Type", type).body(body.toResponseBody(type.toMediaType())).build()

    @Test
    fun realBontoFixtureIsDetectedOnlyByProviderMarker() {
        val captured = """<!DOCTYPE html><html><head><title>Starting avenra-api.bonto.run - Bonto</title></head><body>${"x".repeat(100)} bonto.dev</body></html>"""
        assertTrue(BontoHoldingPage.isHoldingPage(response(200, "text/html; charset=utf-8", captured)))
        assertFalse(BontoHoldingPage.isHoldingPage(response(200, "text/html", "<html>not Bonto</html>")))
        assertFalse(BontoHoldingPage.isHoldingPage(response(401, "application/json", "{}")))
        assertFalse(BontoHoldingPage.isHoldingPage(response(503, "application/json", "{}")))
        assertTrue(BontoHoldingPage.isHoldingPage(response(503, "text/html", "<html>bonto.dev</html>")))
    }

    @Test
    fun monitorPollsUntilReadyAndCachesWarmResultFor60Seconds() = runTest {
        var now = 0L
        var polls = 0
        val monitor = BackendWarmupMonitor(
            baseUrl = "http://localhost/",
            sleeper = { now += it },
            clockMillis = { now },
            readyCheck = { ++polls >= 3 }
        )
        assertTrue(monitor.awaitReady())
        assertEquals(3, polls)
        assertTrue(monitor.awaitReady())
        assertEquals(3, polls)

        now += BackendWarmupMonitor.CACHE_MS - 1L
        assertTrue(monitor.awaitReady())
        assertEquals(3, polls)

        now += 1L
        assertTrue(monitor.awaitReady())
        assertEquals(4, polls)
    }

    @Test
    fun monitorTimesOutAt90SecondsAndTreatsUnavailablePollsAsNotReady() = runTest {
        var now = 0L
        val monitor = BackendWarmupMonitor(
            baseUrl = "http://localhost/",
            sleeper = { now += it },
            clockMillis = { now },
            readyCheck = { false }
        )
        assertFalse(monitor.awaitReady())
        assertEquals(BackendWarmupMonitor.TIMEOUT_MS, now)
    }

    @Test
    fun realHttpReadyJsonWithShortBodyIsReady() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"status\":\"ready\",\"catalog\":{}}")
            )
            server.start()
            var now = 0L
            val monitor = BackendWarmupMonitor(
                baseUrl = server.url("/").toString(),
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
                sleeper = { now = BackendWarmupMonitor.TIMEOUT_MS },
                clockMillis = { now }
            )
            assertTrue(monitor.awaitReady())
            assertEquals("/ready", server.takeRequest().path)
        }
    }

    @Test
    fun realHttp503ThenReadyPollsAgain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"status\":\"starting\"}")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"status\":\"ready\",\"catalog\":{}}")
            )
            server.start()
            var now = 0L
            val monitor = BackendWarmupMonitor(
                baseUrl = server.url("/").toString(),
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
                sleeper = {
                    now = if (server.requestCount >= 2) {
                        BackendWarmupMonitor.TIMEOUT_MS
                    } else {
                        now + BackendWarmupMonitor.POLL_INTERVAL_MS
                    }
                },
                clockMillis = { now }
            )
            assertTrue(monitor.awaitReady())
            assertEquals(2, server.requestCount)
            assertEquals(BackendWarmupMonitor.POLL_INTERVAL_MS, now)
        }
    }

    @Test
    fun realHttpHoldingPageAndNotFoundAreNotReady() = runBlocking {
        for (statusAndBody in listOf(
            200 to ("<!DOCTYPE html><html><head><title>Starting avenra-api.bonto.run - Bonto</title></head><body>bonto.dev${"x".repeat(9_000)}</body></html>"),
            503 to "<!DOCTYPE html><html><head><title>Starting avenra-api.bonto.run - Bonto</title></head><body>bonto.dev</body></html>",
            404 to "{\"status\":\"missing\"}"
        )) {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                        .setResponseCode(statusAndBody.first)
                        .setHeader("Content-Type", if (statusAndBody.first == 404) "application/json" else "text/html")
                        .setBody(statusAndBody.second)
                }
                server.start()
                var now = 0L
                val monitor = BackendWarmupMonitor(
                    baseUrl = server.url("/").toString(),
                    client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
                    sleeper = { now += it },
                    clockMillis = { now }
                )
                assertFalse(monitor.awaitReady())
                assertTrue(server.requestCount > 1)
            }
        }
    }

    @Test
    fun lastPollIsCancelledExactlyAtOverallDeadline() = runTest {
        var polls = 0
        var cancelled = false
        val monitor = BackendWarmupMonitor(
            "http://localhost/", clockMillis = { testScheduler.currentTime },
            readyCheck = {
                polls++
                if (polls < 23) false else try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        )
        val wait = async { monitor.awaitReady() }
        advanceTimeBy(89_999)
        assertEquals(23, polls) // t=0,4,...,88s. Only two seconds remain for the last poll.
        assertFalse(cancelled)
        assertFalse(wait.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(cancelled)
        assertFalse(wait.await())
        assertEquals(90_000L, testScheduler.currentTime)
    }

    @Test
    fun lateSuccessCannotEnterCache() = runTest {
        var now = 0L
        var polls = 0
        val monitor = BackendWarmupMonitor("http://localhost/", clockMillis = { now }, readyCheck = {
            if (++polls == 1) now = 90_001L
            true
        })
        assertFalse(monitor.awaitReady())
        assertTrue(monitor.awaitReady())
        assertEquals(2, polls)
    }

    @Test
    fun inFlightSuccessFromBeforeInvalidationCannotSatisfyAnotherWait() = runTest {
        val old = CompletableDeferred<Boolean>()
        val fresh = CompletableDeferred<Boolean>()
        var polls = 0
        val monitor = BackendWarmupMonitor("http://localhost/", clockMillis = { testScheduler.currentTime },
            readyCheck = { if (++polls == 1) old.await() else fresh.await() })
        val first = async { monitor.awaitReady() }
        runCurrent()
        assertEquals(1, polls)
        monitor.invalidateReadyCache()
        old.complete(true)
        runCurrent()
        assertFalse(first.isCompleted)
        val second = async { monitor.awaitReady() }
        runCurrent()
        assertEquals(2, polls)
        assertFalse(second.isCompleted)
        fresh.complete(true)
        assertTrue(second.await())
        assertTrue(first.await())
    }

    @Test
    fun hangingFinalReadyRequestHonorsRemainingOverallDeadline() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            )
            server.start()
            val budgetMs = 500L
            val monitor = BackendWarmupMonitor(
                baseUrl = server.url("/").toString(),
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
                timeoutMs = budgetMs
            )
            val started = System.nanoTime()
            assertFalse(monitor.awaitReady())
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("awaitReady took ${elapsedMs}ms for ${budgetMs}ms budget", elapsedMs in (budgetMs - 25)..(budgetMs + 300))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun retrofitInterceptorAndRepositoryClassifyHoldingThenLoadHome() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(503).setHeader("Content-Type", "text/html")
                    .setBody("<html><title>Starting avenra-api.bonto.run - Bonto</title>bonto.dev</html>")
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                    .setBody("{\"banners\":[],\"categories\":[],\"featuredProducts\":[]}")
            )
            server.start()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .client(OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                    .addInterceptor(TransientRetryInterceptor(maxRetries = 1, initialDelayMs = 0L))
                    .build())
                .addConverterFactory(GsonConverterFactory.create(Gson()))
                .build()
                .create(ApiService::class.java)

            val result = HomeRepository(api).getHomeData()

            assertTrue("$result", result is NetworkResult.Success)
            assertEquals(2, server.requestCount)
        }
    }

    private fun apiFor(server: MockWebServer, monitor: BackendWarmupMonitor): ApiService {
        val client = NetworkModule.provideOkHttpClient(monitor).newBuilder().proxy(Proxy.NO_PROXY).build()
        return Retrofit.Builder().baseUrl(server.url("/")).client(client)
            .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
    }

    @Test
    fun signupAndCheckoutStorageFailuresKeepServerCodeAndMessage() = runBlocking {
        MockWebServer().use { server ->
            fun failure(message: String) = MockResponse().setResponseCode(503)
                .setHeader("Content-Type", "application/json")
                .setHeader("Retry-After", "0")
                .setBody("""{"status":"error","code":"SERVICE_UNAVAILABLE","message":"$message"}""")
            val signupMessage = "Account session could not be saved. Please try again."
            val orderMessage = "Unable to persist order safely. Please retry with the same Idempotency-Key."
            server.enqueue(failure(signupMessage))
            server.enqueue(failure(orderMessage))
            server.start()
            val session = TestSessionStorage()
            var polls = 0
            val monitor = BackendWarmupMonitor(server.url("/").toString(), readyCheck = { ++polls > 0 })
            assertTrue(monitor.awaitReady())
            val api = apiFor(server, monitor)
            val signup = AuthRepository(api, session, Gson()).signUp("Test", "user@example.test", "test", null, null).first()
            assertEquals(DataError.Server(503, "SERVICE_UNAVAILABLE", signupMessage), (signup as NetworkResult.Error).error)
            assertEquals(1, server.requestCount)
            val checkout = CheckoutRepository(api, session, Gson()).createOrder(
                "q1", ShippingAddress("Name", "0100", "Cairo", "Street"), "key")
            assertEquals("SERVICE_UNAVAILABLE: $orderMessage", checkout.exceptionOrNull()?.message)
            assertEquals(2, server.requestCount)
            assertTrue(monitor.awaitReady())
            assertEquals(1, polls)
        }
    }

    @Test
    fun post408IsNotReplayed() = verifySinglePost(MockResponse().setResponseCode(408))

    @Test
    fun post503RetryAfterZeroIsNotReplayed() = verifySinglePost(
        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
    )

    @Test
    fun disconnectAfterOrderIsNotReplayed() = verifySinglePost(
        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    )

    @Test
    fun interruptedOrderResponseIsNotReplayed() = verifySinglePost(
        MockResponse().setBody("""{"orderId":"incomplete"}""").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
    )

    private fun verifySinglePost(failure: MockResponse) = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(failure)
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"orderId":"o1","orderReference":"A1","quoteId":"q1","itemSubtotal":100,"discountTotal":0,"deliveryFee":0,"finalTotal":100,"currency":"EGP","status":"CONFIRMED","createdAt":"2026-01-01T00:00:00Z"}"""))
            server.start()
            val api = apiFor(server, BackendWarmupMonitor(server.url("/").toString()))
            val repository = CheckoutRepository(api, TestSessionStorage(), Gson())
            val address = ShippingAddress("Name", "0100", "Cairo", "Street")
            val first = repository.createOrder("q1", address, "key-unchanged")
            assertEquals(1, server.requestCount)
            assertTrue(first.isFailure)
            assertFalse(first.exceptionOrNull() is BackendWarmingException)
            val second = repository.createOrder("q1", address, "key-unchanged")
            assertEquals("o1", second.getOrThrow().orderId)
            assertEquals(2, server.requestCount)
            val requests = List(2) { server.takeRequest() }
            requests.forEach {
                assertEquals("POST", it.method)
                assertEquals("/v1/orders", it.path)
                assertEquals("key-unchanged", it.getHeader("Idempotency-Key"))
            }
            val body = requests.first().body.readUtf8()
            assertEquals(body, requests.last().body.readUtf8())
            assertEquals("q1", Gson().fromJson(body, JsonObject::class.java)["quoteId"].asString)
        }
    }

    private class TestSessionStorage : SessionStorage {
        override val currentUser = MutableStateFlow<UserProfile?>(null)
        override val isLoggedIn = MutableStateFlow(false)
        override fun saveSession(user: UserProfile, token: String) = Unit
        override fun clearSession() = Unit
        override fun getToken() = "test-token"
        override fun getUserProfile() = null
    }

    @Test
    fun cancellingAfterHeadersAbortsRealCallAndLeavesNoCachedSuccess() = runBlocking {
        MockWebServer().use { server ->
            fun ready() = MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"status":"ready"}""")
            server.enqueue(ready().setBodyDelay(1, TimeUnit.SECONDS))
            server.enqueue(ready())
            server.start()
            val headers = CompletableDeferred<Call>()
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .eventListener(object : EventListener() {
                    override fun responseHeadersEnd(call: Call, response: Response) {
                        headers.complete(call)
                    }
                }).build()
            val monitor = BackendWarmupMonitor(server.url("/").toString(), client)
            withTimeout(5_000) {
                val poll = async { monitor.awaitReady() }
                val call = headers.await()
                poll.cancelAndJoin()
                assertTrue(poll.isCancelled)
                assertTrue(call.isCanceled())
                assertTrue(monitor.awaitReady())
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun cancellingInFlightPollKeepsResponseWorkOffCallerDispatcher() = runBlocking {
        val caller = Thread.currentThread().name
        val entered = CompletableDeferred<Unit>()
        val bodyClosed = CompletableDeferred<Unit>()
        val releaseResponse = CountDownLatch(1)
        val responseThreads = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            entered.complete(Unit)
            releaseResponse.await(5, TimeUnit.SECONDS)
            val body = object : ResponseBody() {
                private val buffered = object : ForwardingSource(Buffer().writeUtf8("{\"status\":\"ready\"}")) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        responseThreads += Thread.currentThread().name
                        return super.read(sink, byteCount)
                    }

                    override fun close() {
                        responseThreads += Thread.currentThread().name
                        bodyClosed.complete(Unit)
                        super.close()
                    }
                }.buffer()

                override fun contentType() = "application/json".toMediaType()
                override fun contentLength() = -1L
                override fun source() = buffered
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", "application/json").body(body).build()
        }).build()
        val monitor = BackendWarmupMonitor("http://localhost/", client = client)
        val requestJob = launch { monitor.awaitReady() }
        entered.await()
        requestJob.cancelAndJoin()
        releaseResponse.countDown()
        withTimeout(5000) { bodyClosed.await() }
        assertTrue(requestJob.isCancelled)
        assertTrue(responseThreads.isNotEmpty())
        assertFalse(caller in responseThreads)
    }
}
