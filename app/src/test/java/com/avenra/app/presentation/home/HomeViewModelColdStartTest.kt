package com.avenra.app.presentation.home

import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.dao.CartDao
import com.avenra.app.data.local.dao.WishlistDao
import com.avenra.app.data.local.entity.CartEntity
import com.avenra.app.data.local.entity.WishlistEntity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.api.BackendWarmingException
import com.avenra.app.data.remote.api.BackendWarmupMonitor
import com.avenra.app.data.remote.api.NetworkModule
import com.avenra.app.data.remote.api.StubApiService
import com.avenra.app.data.remote.api.TransientRetryInterceptor
import com.avenra.app.data.remote.dto.CategoriesResponseDto
import com.avenra.app.data.remote.dto.CreateOrderRequestDto
import com.avenra.app.data.remote.dto.HomeResponseDto
import com.avenra.app.data.remote.dto.OrderHistoryResponseDto
import com.avenra.app.data.remote.dto.OrderResponseDto
import com.avenra.app.data.remote.dto.ProductDetailResponseDto
import com.avenra.app.data.remote.dto.ProductsResponseDto
import com.avenra.app.data.remote.dto.ProfileResponseDto
import com.avenra.app.data.remote.dto.SignInRequestDto
import com.avenra.app.data.remote.dto.SignUpRequestDto
import com.avenra.app.data.repository.AuthRepository
import com.avenra.app.data.repository.CartRepository
import com.avenra.app.data.repository.CategoryRepository
import com.avenra.app.data.repository.CheckoutRepository
import com.avenra.app.data.repository.HomeRepository
import com.avenra.app.data.repository.OrderHistoryRepository
import com.avenra.app.data.repository.ProductRepository
import com.avenra.app.data.repository.WishlistRepository
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.ShippingAddress
import com.avenra.app.domain.model.UserProfile
import com.google.gson.Gson
import java.net.Proxy
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelColdStartTest {
    private val dispatcher = StandardTestDispatcher()
    private val sampleHome = HomeResponseDto(banners = emptyList(), categories = emptyList(), featuredProducts = emptyList())
    private lateinit var viewModel: HomeViewModel

    @Before
    fun setup() = Dispatchers.setMain(dispatcher)

    @After
    fun cleanup() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private fun createViewModel(
        getHome: suspend () -> HomeResponseDto,
        readyCheck: suspend () -> Boolean,
        advanceClockOnSleep: Boolean = true
    ): Pair<HomeViewModel, () -> Long> {
        var now = 0L
        val monitor = BackendWarmupMonitor(
            baseUrl = "http://localhost/",
            sleeper = { if (advanceClockOnSleep) now += it },
            clockMillis = { now },
            readyCheck = readyCheck
        )
        val api = object : StubApiService() {
            override suspend fun getHome(): HomeResponseDto = getHome()
        }
        val vm = HomeViewModel(
            repository = HomeRepository(api),
            cartRepository = CartRepository(NoOpCartDao()),
            wishlistRepository = WishlistRepository(NoOpWishlistDao()),
            warmupMonitor = monitor
        )
        viewModel = vm
        return vm to { now }
    }

    @Test
    fun normalHomeLoadSucceedsWithoutPollingReadiness() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        val (vm, _) = createViewModel(
            getHome = {
                homeCalls++
                sampleHome
            },
            readyCheck = {
                readyPolls++
                true
            }
        )

        runCurrent()

        assertEquals(1, homeCalls)
        assertEquals(0, readyPolls)
        assertTrue(vm.uiState.value is HomeUiState.Success)
    }

    @Test
    fun warmingHomeResponseWaitsForReadyThenAutoReloadsWithoutManualRetry() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        val gate = CompletableDeferred<Boolean>()
        val (vm, _) = createViewModel(
            getHome = {
                homeCalls++
                if (homeCalls == 1) throw BackendWarmingException()
                sampleHome
            },
            readyCheck = {
                readyPolls++
                gate.await()
            }
        )

        runCurrent()

        assertEquals(1, homeCalls)
        assertEquals(1, readyPolls)
        assertEquals(HomeUiState.WakingUp(timedOut = false), vm.uiState.value)

        // Duplicate calls while warming must not launch concurrent requests
        vm.loadHomeData()
        vm.retry()
        runCurrent()
        assertEquals(1, homeCalls)
        assertEquals(1, readyPolls)

        gate.complete(true)
        runCurrent()

        assertEquals(2, homeCalls)
        assertTrue(vm.uiState.value is HomeUiState.Success)
    }

    @Test
    fun warmingTimeoutStopsAfter90SecondsAndShowsTimedOutStateWithWorkingRetry() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        var backendReady = false
        val (vm, clock) = createViewModel(
            getHome = {
                homeCalls++
                if (!backendReady) throw BackendWarmingException()
                sampleHome
            },
            readyCheck = {
                readyPolls++
                backendReady
            }
        )

        runCurrent()

        assertEquals(1, homeCalls)
        assertTrue(readyPolls > 1)
        assertEquals(BackendWarmupMonitor.TIMEOUT_MS, clock())
        assertEquals(HomeUiState.WakingUp(timedOut = true), vm.uiState.value)

        backendReady = true
        vm.retry()
        runCurrent()

        assertEquals(2, homeCalls)
        assertTrue(vm.uiState.value is HomeUiState.Success)
    }

    @Test
    fun secondWarmingResponseStopsWithoutReportingDeadlineExpiration() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        val (vm, _) = createViewModel(
            getHome = {
                homeCalls++
                throw BackendWarmingException()
            },
            readyCheck = {
                readyPolls++
                true
            }
        )

        runCurrent()

        assertEquals(2, homeCalls)
        assertEquals(1, readyPolls)
        assertEquals(HomeUiState.StillStarting, vm.uiState.value)
    }

    @Test
    fun staleReadyCacheIsInvalidatedWhenApiWarmsAgainAndManualRetryPollsFreshly() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        var now = 0L
        val monitor = BackendWarmupMonitor(
            baseUrl = "http://localhost/",
            sleeper = { now += it },
            clockMillis = { now },
            readyCheck = { readyPolls++; true }
        )
        val api = object : StubApiService() {
            override suspend fun getHome(): HomeResponseDto {
                homeCalls++
                if (homeCalls <= 2) {
                    if (homeCalls == 2) now = 30_000L
                    throw BackendWarmingException()
                }
                return sampleHome
            }
        }
        val vm = HomeViewModel(
            HomeRepository(api), CartRepository(NoOpCartDao()), WishlistRepository(NoOpWishlistDao()), monitor
        )
        viewModel = vm

        runCurrent()
        assertEquals(2, homeCalls)
        assertEquals(1, readyPolls)
        assertEquals(HomeUiState.StillStarting, vm.uiState.value)

        vm.retry()
        runCurrent()

        assertEquals(2, readyPolls)
        assertEquals(3, homeCalls)
        assertTrue(vm.uiState.value is HomeUiState.Success)
    }

    @Test
    fun completeHomeRecoveryExhaustsRetriesThenPollsAndReloads() = runBlocking {
        // Use real time for sockets. Gate the interval so the inline waiting state is observable.
        Dispatchers.setMain(Dispatchers.Unconfined)
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(holdingPage(200)) }
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Content-Type", "application/json")
                .setBody("""{"status":"starting"}"""))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"status":"ready","catalog":{}}"""))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"banners":[],"categories":[],"featuredProducts":[]}"""))
            server.start()
            val starting = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val monitor = BackendWarmupMonitor(
                baseUrl = server.url("/").toString(),
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
                sleeper = {
                    starting.complete(Unit)
                    resume.await()
                }
            )
            val client = NetworkModule.provideOkHttpClient(monitor).newBuilder().proxy(Proxy.NO_PROXY).build()
            val api = Retrofit.Builder().baseUrl(server.url("/")).client(client)
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            viewModel = HomeViewModel(HomeRepository(api), CartRepository(NoOpCartDao()),
                WishlistRepository(NoOpWishlistDao()), monitor)
            withTimeout(12_000) {
                starting.await()
                assertEquals(HomeUiState.WakingUp(false), viewModel.uiState.value)
                assertEquals(4, server.requestCount)
                resume.complete(Unit)
                viewModel.uiState.first { it is HomeUiState.Success }
            }
            assertTrue(viewModel.uiState.value is HomeUiState.Success)
            assertEquals(6, server.requestCount)
            assertEquals(
                listOf("/v1/home", "/v1/home", "/v1/home", "/ready", "/ready", "/v1/home"),
                List(6) { server.takeRequest().also { assertEquals("GET", it.method) }.path }
            )
        }
    }

    private fun holdingPage(code: Int) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "text/html; charset=utf-8")
        .setBody("<html><title>Starting avenra-api.bonto.run - Bonto</title>bonto.dev</html>")

    @Test
    fun realWarmingResponsesInvalidateSharedReadinessAcrossRepositories() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            var now = 0L
            val monitor = BackendWarmupMonitor(server.url("/").toString(),
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(), clockMillis = { now })
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .addInterceptor(TransientRetryInterceptor(maxRetries = 0, onWarming = monitor::invalidateReadyCache))
                .build()
            val api = Retrofit.Builder().baseUrl(server.url("/")).client(client)
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val session = FakeSession()
            val auth = AuthRepository(api, session, Gson())
            val checkout = CheckoutRepository(api, session, Gson())
            val address = ShippingAddress("Test", "0100", "Cairo", "Street")
            val calls = listOf<suspend () -> Throwable?>(
                { (HomeRepository(api).getHomeData() as NetworkResult.Error).throwable },
                { (CategoryRepository(api).getCategories() as NetworkResult.Error).throwable },
                { (ProductRepository(api).getProducts() as NetworkResult.Error).throwable },
                { (ProductRepository(api).getProductById("p1") as NetworkResult.Error).throwable },
                { (OrderHistoryRepository(session, api).getOrderHistory() as NetworkResult.Error).throwable },
                { (auth.fetchCurrentProfile().first() as NetworkResult.Error).throwable },
                { (auth.signUp("Test", "user@example.test", "test", null, null).first() as NetworkResult.Error).throwable },
                { (auth.signIn("user@example.test", "test").first() as NetworkResult.Error).throwable },
                { checkout.requestQuote(emptyList(), address).exceptionOrNull() },
                { checkout.createOrder("q1", address, "key").exceptionOrNull() }
            )
            fun ready() = MockResponse().setHeader("Content-Type", "application/json").setBody("""{"status":"ready"}""")
            server.enqueue(ready())
            assertTrue(monitor.awaitReady())
            assertEquals("/ready", server.takeRequest().path)
            now = 30_000L
            calls.forEachIndexed { index, request ->
                assertTrue(monitor.awaitReady())
                assertEquals(1 + 2 * index, server.requestCount)
                server.enqueue(holdingPage(503))
                server.enqueue(ready())
                assertTrue(request() is BackendWarmingException)
                assertTrue(monitor.awaitReady())
                assertEquals(3 + 2 * index, server.requestCount)
                assertTrue(server.takeRequest().path!!.startsWith("/v1/"))
                assertEquals("/ready", server.takeRequest().path)
            }
            assertFalse(session.cleared)
        }
    }

    @Test
    fun unknownHostExceptionFailsFastWithoutPollingReadinessEvenOnRetry() = runTest(dispatcher) {
        var homeCalls = 0
        var readyPolls = 0
        val (vm, _) = createViewModel(
            getHome = {
                homeCalls++
                throw UnknownHostException("Unable to resolve host")
            },
            readyCheck = {
                readyPolls++
                true
            }
        )

        runCurrent()

        assertEquals(1, homeCalls)
        assertEquals(0, readyPolls)
        assertTrue(vm.uiState.value is HomeUiState.Error)

        vm.retry()
        runCurrent()

        assertEquals(2, homeCalls)
        assertEquals(0, readyPolls)
        assertTrue(vm.uiState.value is HomeUiState.Error)
    }

    @Test
    fun losingDnsDuringWarmupExitsWithNetworkErrorInsteadOfWaitingForFullDeadline() = runTest(dispatcher) {
        var readyPolls = 0
        var sleeps = 0
        val monitor = BackendWarmupMonitor(
            baseUrl = "http://localhost/",
            sleeper = { sleeps++ },
            readyCheck = {
                readyPolls++
                if (readyPolls == 1) false else throw UnknownHostException("DNS was lost")
            }
        )
        val api = object : StubApiService() {
            override suspend fun getHome(): HomeResponseDto = throw BackendWarmingException()
        }
        val vm = HomeViewModel(
            HomeRepository(api), CartRepository(NoOpCartDao()), WishlistRepository(NoOpWishlistDao()), monitor
        )
        viewModel = vm

        runCurrent()

        assertEquals(2, readyPolls)
        assertEquals(1, sleeps)
        assertTrue(vm.uiState.value is HomeUiState.Error)
    }

    @Test
    fun allNetworkRepositoriesPreserveBackendWarmingClassification() = runTest(dispatcher) {
        val warmingApi = object : StubApiService() {
            override suspend fun getHome(): HomeResponseDto = throw BackendWarmingException()
            override suspend fun getCategories(): CategoriesResponseDto = throw BackendWarmingException()
            override suspend fun getProducts(categoryId: String?, query: String?): ProductsResponseDto = throw BackendWarmingException()
            override suspend fun getProductById(productId: String): ProductDetailResponseDto = throw BackendWarmingException()
            override suspend fun signUp(request: SignUpRequestDto) = throw BackendWarmingException()
            override suspend fun signIn(request: SignInRequestDto) = throw BackendWarmingException()
            override suspend fun getProfile(token: String): ProfileResponseDto = throw BackendWarmingException()
            override suspend fun getOrderHistory(token: String): OrderHistoryResponseDto = throw BackendWarmingException()
            override suspend fun createOrder(
                token: String,
                idempotencyKey: String,
                request: CreateOrderRequestDto
            ): OrderResponseDto = throw BackendWarmingException()
        }
        val session = FakeSession()
        val gson = Gson()

        assertEquals(DataError.Warming, (HomeRepository(warmingApi).getHomeData() as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (CategoryRepository(warmingApi).getCategories() as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (ProductRepository(warmingApi).getProducts() as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (ProductRepository(warmingApi).getProductById("p1") as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (OrderHistoryRepository(session, warmingApi).getOrderHistory() as NetworkResult.Error).error)

        val authRepo = AuthRepository(warmingApi, session, gson)
        assertEquals(DataError.Warming, (authRepo.signIn("a@b.com", "pw").first() as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (authRepo.signUp("Name", "a@b.com", "pw", null, null).first() as NetworkResult.Error).error)
        assertEquals(DataError.Warming, (authRepo.fetchCurrentProfile().first() as NetworkResult.Error).error)
        assertFalse(session.cleared)

        val checkoutResult = CheckoutRepository(warmingApi, session, gson).createOrder(
            quoteId = "q1",
            address = ShippingAddress("Name", "0100", "Cairo", "Street 1"),
            idempotencyKey = "idem-1"
        )
        assertTrue(checkoutResult.exceptionOrNull() is BackendWarmingException)
        assertFalse(session.cleared)
    }

    @Test
    fun categoryAndProductRepositoriesRethrowCancellation() = runTest(dispatcher) {
        val api = object : StubApiService() {
            override suspend fun getCategories(): CategoriesResponseDto = throw CancellationException("cancelled")
            override suspend fun getProducts(categoryId: String?, query: String?): ProductsResponseDto = throw CancellationException("cancelled")
            override suspend fun getProductById(productId: String): ProductDetailResponseDto = throw CancellationException("cancelled")
        }
        val calls = listOf<suspend () -> Any>(
            { CategoryRepository(api).getCategories() },
            { ProductRepository(api).getProducts() },
            { ProductRepository(api).getProductById("p1") }
        )
        calls.forEach { call ->
            try {
                call()
                throw AssertionError("CancellationException should escape repository")
            } catch (_: CancellationException) {
                // Expected: cancellation is not translated into a NetworkResult.Error.
            }
        }
    }

    private class FakeSession : SessionStorage {
        var cleared = false
        override val currentUser = MutableStateFlow<UserProfile?>(UserProfile("u1", "Test", "a@b.com"))
        override val isLoggedIn = MutableStateFlow(true)
        override fun getToken() = "token"
        override fun getUserProfile() = currentUser.value
        override fun saveSession(user: UserProfile, token: String) = Unit
        override fun clearSession() {
            cleared = true
            isLoggedIn.value = false
            currentUser.value = null
        }
    }

    private class NoOpCartDao : CartDao {
        override fun observeCartItems(): Flow<List<CartEntity>> = flowOf(emptyList())
        override suspend fun getCartItemById(id: String): CartEntity? = null
        override fun observeTotalQuantity(): Flow<Int?> = flowOf(0)
        override suspend fun upsertCartItem(item: CartEntity) = Unit
        override suspend fun updateCartItem(item: CartEntity) = Unit
        override suspend fun deleteCartItem(item: CartEntity) = Unit
        override suspend fun deleteCartItemById(id: String) = Unit
        override suspend fun clearCart() = Unit
        override suspend fun readCheckoutCart(): List<CartEntity> = emptyList()
        override fun deleteCheckoutCart() = Unit
    }

    private class NoOpWishlistDao : WishlistDao {
        override fun observeWishlistItems(): Flow<List<WishlistEntity>> = flowOf(emptyList())
        override fun observeWishlistProductIds(): Flow<List<String>> = flowOf(emptyList())
        override fun observeIsWishlisted(productId: String): Flow<Boolean> = flowOf(false)
        override suspend fun isWishlisted(productId: String): Boolean = false
        override suspend fun insertWishlistItem(entity: WishlistEntity) = Unit
        override suspend fun deleteWishlistItemById(productId: String) = Unit
        override suspend fun clearWishlist() = Unit
    }
}
