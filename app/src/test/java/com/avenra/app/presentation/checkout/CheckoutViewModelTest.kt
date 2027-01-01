package com.avenra.app.presentation.checkout

import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.dao.CartDao
import com.avenra.app.data.local.entity.CartEntity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.remote.api.BackendWarmingException
import com.avenra.app.data.remote.api.StubApiService
import com.avenra.app.data.remote.dto.CheckoutQuoteRequestDto
import com.avenra.app.data.remote.dto.CheckoutQuoteResponseDto
import com.avenra.app.data.remote.dto.CreateOrderRequestDto
import com.avenra.app.data.remote.dto.OrderResponseDto
import com.avenra.app.data.remote.dto.QuoteItemSnapshotDto
import com.avenra.app.data.repository.CartRepository
import com.avenra.app.data.repository.CheckoutRepository
import com.avenra.app.domain.model.Product
import com.avenra.app.domain.model.ShippingAddress
import com.avenra.app.domain.model.UserProfile
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class CheckoutViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeCartDao : CartDao {
        var beforeClear: suspend () -> Unit = {}
        var beforeCheckoutCartRead: suspend () -> Unit = {}
        val itemsFlow = MutableStateFlow<List<CartEntity>>(emptyList())

        override fun observeCartItems(): Flow<List<CartEntity>> = itemsFlow
        override suspend fun getCartItemById(id: String): CartEntity? = itemsFlow.value.find { it.id == id }
        override fun observeTotalQuantity(): Flow<Int?> = itemsFlow.map { it.sumOf { item -> item.quantity } }
        override suspend fun upsertCartItem(item: CartEntity) {
            itemsFlow.value = itemsFlow.value.filterNot { it.id == item.id } + item
        }
        override suspend fun updateCartItem(item: CartEntity) {
            itemsFlow.value = itemsFlow.value.map { if (it.id == item.id) item else it }
        }
        override suspend fun deleteCartItem(item: CartEntity) {
            itemsFlow.value = itemsFlow.value.filterNot { it.id == item.id }
        }
        override suspend fun deleteCartItemById(id: String) {
            itemsFlow.value = itemsFlow.value.filterNot { it.id == id }
        }
        override suspend fun clearCart() {
            itemsFlow.value = emptyList()
        }

        override suspend fun readCheckoutCart(): List<CartEntity> {
            beforeCheckoutCartRead()
            return itemsFlow.value.sortedWith(compareByDescending<CartEntity> { it.addedAt }.thenBy { it.id })
        }

        override fun deleteCheckoutCart() {
            itemsFlow.value = emptyList()
        }

        override suspend fun clearCheckoutCart(
            expected: List<CartEntity>,
            deleteIfCurrent: (() -> Unit) -> Unit
        ) {
            beforeClear()
            super.clearCheckoutCart(expected, deleteIfCurrent)
        }
    }

    private class FakeSessionStorage : SessionStorage {
        private val _currentUser = MutableStateFlow<UserProfile?>(null)
        override val currentUser: StateFlow<UserProfile?> = _currentUser.asStateFlow()

        private val _isLoggedIn = MutableStateFlow(false)
        override val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

        private var token: String? = null
        override val sessionRevision = MutableStateFlow(0L)

        @Synchronized
        override fun saveSession(user: UserProfile, token: String) {
            val changed = this.token != token || _currentUser.value?.id != user.id
            this.token = token
            _currentUser.value = user.copy(isLoggedIn = true)
            _isLoggedIn.value = true
            if (changed) sessionRevision.value++
        }

        @Synchronized
        override fun clearSession() {
            val changed = token != null || _currentUser.value != null
            this.token = null
            _currentUser.value = null
            _isLoggedIn.value = false
            if (changed) sessionRevision.value++
        }

        override fun getToken(): String? = token
        override fun getUserProfile(): UserProfile? = _currentUser.value
    }

    private class FakeCheckoutApiService(
        var quoteShouldSucceed: Boolean = true,
        var quoteErrorCode: String = "ERROR",
        var quoteErrorMessage: String = "Quote Error",
        var orderShouldSucceed: Boolean = true,
        var orderErrorCode: String = "ERROR",
        var orderErrorMessage: String = "Order Error",
        var lastIdempotencyKey: String? = null,
        var orderRequestCount: Int = 0,
        val capturedIdempotencyKeys: MutableList<String> = mutableListOf(),
        var firstOrderFailure: Exception? = null,
        var lastQuoteDeliveryMethod: String? = null
    ) : StubApiService() {
        var quoteRequests = 0
        val attempts = mutableListOf<CreateOrderRequestDto>()
        val orders = mutableMapOf<String, OrderResponseDto>()
        var beforeOrderResponse: suspend () -> Unit = {}
        var beforeQuoteResponse: suspend () -> Unit = {}
        var beforeOrderConfirmation: suspend () -> Unit = {}

        override suspend fun createCheckoutQuote(token: String, request: CheckoutQuoteRequestDto): CheckoutQuoteResponseDto {
            quoteRequests++
            lastQuoteDeliveryMethod = request.deliveryMethod
            beforeQuoteResponse()
            if (!quoteShouldSucceed) {
                val errorBody = "{\"status\":\"error\",\"code\":\"$quoteErrorCode\",\"message\":\"$quoteErrorMessage\"}"
                    .toResponseBody("application/json".toMediaTypeOrNull())
                val statusCode = if (quoteErrorCode == "UNAUTHORIZED") 401 else 409
                throw HttpException(Response.error<Any>(statusCode, errorBody))
            }
            val deliveryFee = if (request.deliveryMethod == "EXPRESS") 100.0 else 50.0
            val subtotal = request.items.sumOf { 100.0 * it.quantity }
            return CheckoutQuoteResponseDto(
                quoteId = "quote_test_${request.deliveryMethod.lowercase()}_${quoteRequests}",
                items = request.items.map {
                    QuoteItemSnapshotDto(
                        productId = it.productId,
                        title = "Product ${it.productId}",
                        unitPrice = 100.0,
                        quantity = it.quantity,
                        totalPrice = 100.0 * it.quantity
                    )
                },
                itemSubtotal = subtotal,
                discountTotal = 0.0,
                deliveryFee = deliveryFee,
                finalTotal = subtotal + deliveryFee,
                currency = "EGP",
                quoteExpiry = "2026-08-14T20:00:00Z",
                deliveryMethod = request.deliveryMethod
            )
        }

        override suspend fun createOrder(token: String, idempotencyKey: String, request: CreateOrderRequestDto): OrderResponseDto {
            orderRequestCount++
            lastIdempotencyKey = idempotencyKey
            capturedIdempotencyKeys.add(idempotencyKey)
            attempts += request
            beforeOrderConfirmation()
            val failure = firstOrderFailure.takeIf { orderRequestCount == 1 }
            if (failure != null && failure !is SocketTimeoutException) throw failure
            orders[idempotencyKey]?.let { return it }
            if (!orderShouldSucceed) {
                val errorBody = "{\"status\":\"error\",\"code\":\"$orderErrorCode\",\"message\":\"$orderErrorMessage\"}"
                    .toResponseBody("application/json".toMediaTypeOrNull())
                val statusCode = if (orderErrorCode == "UNAUTHORIZED") 401 else 409
                throw HttpException(Response.error<Any>(statusCode, errorBody))
            }
            val order = OrderResponseDto(
                orderId = "ord_test_999",
                orderReference = "AVN-TEST-999",
                quoteId = request.quoteId,
                itemSubtotal = 200.0,
                discountTotal = 0.0,
                deliveryFee = 50.0,
                finalTotal = 250.0,
                currency = "EGP",
                status = "CONFIRMED",
                createdAt = "2026-08-14T19:00:00Z"
            )
            orders[idempotencyKey] = order
            // Simulate a successful write followed by a lost response.
            if (failure != null) throw failure
            beforeOrderResponse()
            return order
        }

        override suspend fun revokeSession(token: String) = Unit
    }

    private val sampleAddress = ShippingAddress(
        fullName = "Mohamed Nabil",
        phone = "01012345678",
        city = "Cairo",
        addressLine = "90th Street, New Cairo"
    )

    @Test
    fun requestQuote_withEmptyAddressFields_setsValidationError() {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        val fakeDao = FakeCartDao()
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(ShippingAddress(fullName = "", phone = "", city = "", addressLine = ""))

        val state = viewModel.uiState.value
        assertTrue(state is CheckoutUiState.AddressForm)
        assertEquals("All shipping address fields are required.", (state as CheckoutUiState.AddressForm).validationError)
    }

    @Test
    fun requestQuote_withEmptyCart_emitsEmptyCartError() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is CheckoutUiState.Error)
        assertEquals("Your cart is empty.", (state as CheckoutUiState.Error).message)
    }

    @Test
    fun requestQuote_withValidCartAndAddress_emitsQuoteSuccess() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress, deliveryMethod = "STANDARD")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is CheckoutUiState.QuoteSuccess)
        val quoteState = state as CheckoutUiState.QuoteSuccess
        assertEquals("quote_test_standard_1", quoteState.quote.quoteId)
        assertEquals(200.0, quoteState.quote.itemSubtotal, 0.001)
        assertEquals(50.0, quoteState.quote.deliveryFee, 0.001)
        assertEquals(250.0, quoteState.quote.finalTotal, 0.001)
        assertEquals("STANDARD", quoteState.quote.deliveryMethod)
    }

    @Test
    fun requestQuote_whenOutOfStock_setsOutOfStockErrorFlag() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService(
            quoteShouldSucceed = false,
            quoteErrorCode = "OUT_OF_STOCK",
            quoteErrorMessage = "Requested quantity exceeds stock."
        )
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 10, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is CheckoutUiState.Error)
        val errorState = state as CheckoutUiState.Error
        assertTrue(errorState.isOutOfStock)
        assertFalse(errorState.isPriceChanged)
        assertFalse(errorState.isExpired)
    }

    // -------------------------------------------------------------
    // Target Verification 1: PRICE_CHANGED
    // -------------------------------------------------------------
    @Test
    fun priceChanged_simulation_setsCorrectError_preservesCart_andResetsIdempotencyKey() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        // Generate initial quote
        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.QuoteSuccess)

        // Simulate PRICE_CHANGED on order creation
        fakeApi.orderShouldSucceed = false
        fakeApi.orderErrorCode = "PRICE_CHANGED"
        fakeApi.orderErrorMessage = "Price for item prod_1 has changed."

        viewModel.confirmOrder()
        advanceUntilIdle()

        val errorState = viewModel.uiState.value
        assertTrue("State must be Error", errorState is CheckoutUiState.Error)
        val error = errorState as CheckoutUiState.Error
        assertTrue("isPriceChanged flag must be true", error.isPriceChanged)
        assertFalse(error.isOutOfStock)
        assertFalse(error.isExpired)
        assertTrue(error.message.contains("PRICE_CHANGED"))

        // Verify cart is NOT cleared
        assertEquals("Cart items must be preserved", 1, fakeDao.itemsFlow.value.size)

        val firstIdempotencyKey = fakeApi.lastIdempotencyKey
        assertNotNull(firstIdempotencyKey)

        // Request a refreshed quote and confirm order successfully
        fakeApi.orderShouldSucceed = true
        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.QuoteSuccess)

        viewModel.confirmOrder()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.OrderSuccess)

        val secondIdempotencyKey = fakeApi.lastIdempotencyKey
        assertNotNull(secondIdempotencyKey)
        assertNotEquals("Fresh quote must use a distinct Idempotency-Key", firstIdempotencyKey, secondIdempotencyKey)
        assertTrue("Cart must be cleared after successful order", fakeDao.itemsFlow.value.isEmpty())
    }

    // -------------------------------------------------------------
    // Target Verification 2: QUOTE_EXPIRED
    // -------------------------------------------------------------
    @Test
    fun quoteExpired_simulation_setsExpiredFlag_preservesCart_andAllowsFreshQuoteWithNewKey() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        // 1. Initial Quote
        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.QuoteSuccess)

        // 2. Order fails due to QUOTE_EXPIRED
        fakeApi.orderShouldSucceed = false
        fakeApi.orderErrorCode = "QUOTE_EXPIRED"
        fakeApi.orderErrorMessage = "Quote quote_test_standard_1 has expired. Please refresh your quote."

        viewModel.confirmOrder()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue("State must be Error", state is CheckoutUiState.Error)
        val errorState = state as CheckoutUiState.Error
        assertTrue("isExpired flag must be true", errorState.isExpired)
        assertFalse(errorState.isPriceChanged)
        assertFalse(errorState.isOutOfStock)

        // 3. Cart remains intact
        assertEquals("Cart must not be cleared on quote expiration", 1, fakeDao.itemsFlow.value.size)
        val expiredKey = fakeApi.lastIdempotencyKey

        // 4. Request fresh quote
        fakeApi.orderShouldSucceed = true
        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.QuoteSuccess)

        // 5. Confirm order with fresh quote
        viewModel.confirmOrder()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.OrderSuccess)

        val freshKey = fakeApi.lastIdempotencyKey
        assertNotNull(freshKey)
        assertNotEquals("Fresh quote must receive a fresh idempotency key", expiredKey, freshKey)
        assertTrue("Cart is cleared upon successful order placement", fakeDao.itemsFlow.value.isEmpty())
    }

    // -------------------------------------------------------------
    // Target Verification 3: IDEMPOTENCY RETRY & DUPLICATE PROTECTION
    // -------------------------------------------------------------
    @Test
    fun lostOrderResponse_manualRetryRecoversOneOrder() = runTest(testDispatcher) {
        verifyManualRetry(SocketTimeoutException("response lost"), expectedOrdersBeforeRetry = 1)
    }

    @Test
    fun warmingOrder_manualRetryPreservesQuoteAndCart() = runTest(testDispatcher) {
        verifyManualRetry(BackendWarmingException(), expectedOrdersBeforeRetry = 0)
    }

    @Test
    fun cancelledConfirmationRestoresConfirmationAndReleasesSubmissionGuard() = runTest(testDispatcher) {
        verifyManualRetry(CancellationException("cancelled"), expectedOrdersBeforeRetry = 0)
    }

    private suspend fun TestScope.verifyManualRetry(
        failure: Exception,
        expectedOrdersBeforeRetry: Int
    ) {
        val api = FakeCheckoutApiService(firstOrderFailure = failure)
        val storage = FakeSessionStorage()
        storage.saveSession(UserProfile("u1", "Test", "user@example.test"), "session")
        val dao = FakeCartDao()
        val item = CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        dao.upsertCartItem(item)
        val vm = CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, PendingCheckoutOrders())
        vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        val original = vm.uiState.value as CheckoutUiState.QuoteSuccess
        vm.confirmOrder()
        advanceUntilIdle()

        assertEquals(1, api.orderRequestCount)
        assertEquals(expectedOrdersBeforeRetry, api.orders.size)
        assertEquals(listOf(item), dao.itemsFlow.value)
        val key = api.capturedIdempotencyKeys.single()
        assertTrue(key.isNotBlank())
        if (failure is CancellationException) {
            assertEquals(original, vm.uiState.value)
            vm.confirmOrder()
        } else {
            val error = vm.uiState.value as CheckoutUiState.Error
            assertEquals(original, error.retryConfirmation)
            assertEquals(sampleAddress, error.shippingAddress)
            vm.retry()
            vm.retry() // A double tap must not start a third confirmation.
        }
        advanceUntilIdle()

        assertEquals(1, api.quoteRequests)
        assertEquals(2, api.orderRequestCount)
        assertEquals(listOf(key, key), api.capturedIdempotencyKeys)
        assertEquals(listOf(original.quote.quoteId, original.quote.quoteId), api.attempts.map { it.quoteId })
        assertEquals(api.attempts.first(), api.attempts.last())
        val address = api.attempts.first().shippingAddress
        assertEquals(sampleAddress, ShippingAddress(address.fullName, address.phone, address.city, address.addressLine))
        assertEquals(1, api.orders.size)
        val confirmed = vm.uiState.value as CheckoutUiState.OrderSuccess
        assertEquals(api.orders.getValue(key).orderId, confirmed.orderResult.orderId)
        assertTrue(dao.itemsFlow.value.isEmpty())
    }

    @Test
    fun reopeningCheckoutAfterLostResponseReusesQuoteAndKey() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService(firstOrderFailure = SocketTimeoutException("response lost"))
        val storage = FakeSessionStorage()
        storage.saveSession(UserProfile("u1", "Test", "user@example.test"), "session")
        val dao = FakeCartDao()
        val item = CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        dao.upsertCartItem(item)
        val orders = PendingCheckoutOrders()
        fun openCheckout() =
            CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, orders)
        val original = openCheckout()
        original.requestQuote(sampleAddress)
        advanceUntilIdle()
        val quote = original.uiState.value as CheckoutUiState.QuoteSuccess
        original.confirmOrder()
        advanceUntilIdle()
        assertEquals(1, api.orders.size)
        assertEquals(listOf(item), dao.itemsFlow.value)
        original.viewModelScope.cancel()

        val reopened = openCheckout()
        assertEquals(quote, (reopened.uiState.value as CheckoutUiState.Error).retryConfirmation)
        reopened.backToAddress()
        reopened.requestQuote(sampleAddress.copy(city = "Alexandria"))
        reopened.confirmOrder()
        advanceUntilIdle()
        assertEquals(1, api.quoteRequests)
        assertEquals(1, api.orderRequestCount)

        reopened.retry()
        advanceUntilIdle()
        assertEquals(2, api.orderRequestCount)
        assertEquals(1, api.quoteRequests)
        val firstKey = api.capturedIdempotencyKeys.first()
        assertTrue(firstKey.isNotBlank())
        assertEquals(listOf(firstKey, firstKey), api.capturedIdempotencyKeys)
        assertEquals(api.attempts.first(), api.attempts.last())
        assertEquals(1, api.orders.size)
        assertEquals(api.orders.getValue(firstKey).orderId,
            (reopened.uiState.value as CheckoutUiState.OrderSuccess).orderResult.orderId)
        assertTrue(dao.itemsFlow.value.isEmpty())
    }

    @Test
    fun changedSessionCannotReplayOrReplaceUncertainOrder() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService(firstOrderFailure = SocketTimeoutException("response lost"))
        val storage = FakeSessionStorage()
        val user = UserProfile("u1", "Test", "user@example.test")
        storage.saveSession(user, "session")
        val dao = FakeCartDao()
        dao.upsertCartItem(CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black"))
        val orders = PendingCheckoutOrders()
        fun openCheckout() =
            CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, orders)
        val original = openCheckout()
        original.requestQuote(sampleAddress)
        advanceUntilIdle()
        original.confirmOrder()
        advanceUntilIdle()
        original.viewModelScope.cancel()

        storage.saveSession(user, "another-session")
        val reopened = openCheckout()
        val state = reopened.uiState.value as CheckoutUiState.Error
        assertNull(state.retryConfirmation)
        assertTrue(state.message.contains("Order History"))
        reopened.retry()
        reopened.requestQuote(sampleAddress)
        reopened.confirmOrder()
        advanceUntilIdle()
        assertEquals(1, api.quoteRequests)
        assertEquals(1, api.orderRequestCount)
        assertEquals(1, api.orders.size)
    }

    @Test
    fun rejectedQuoteAfterLostResponseDoesNotUnlockNewOrder() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService(firstOrderFailure = SocketTimeoutException("response lost"))
        val storage = FakeSessionStorage()
        storage.saveSession(UserProfile("u1", "Test", "user@example.test"), "session")
        val dao = FakeCartDao()
        dao.upsertCartItem(CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black"))
        val vm = CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao),
            storage, PendingCheckoutOrders())
        vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        vm.confirmOrder()
        advanceUntilIdle()
        assertEquals(1, api.orders.size)

        // The server can no longer return the earlier result for this key.
        api.orders.clear()
        api.orderShouldSucceed = false
        api.orderErrorCode = "QUOTE_EXPIRED"
        api.orderErrorMessage = "The checkout quote has expired."
        vm.retry()
        advanceUntilIdle()

        val state = vm.uiState.value as CheckoutUiState.Error
        assertTrue(state.message.contains("Order History"))
        assertNotNull(state.retryConfirmation)
        vm.requestQuote(sampleAddress)
        vm.confirmOrder()
        advanceUntilIdle()
        assertEquals(1, api.quoteRequests)
        assertEquals(2, api.orderRequestCount)
        assertEquals(1, api.capturedIdempotencyKeys.distinct().size)
        assertEquals(1, dao.itemsFlow.value.size)
    }

    @Test
    fun cancellationWhileClearingCartKeepsConfirmedOrderAndNeverResubmits() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService()
        val storage = FakeSessionStorage()
        storage.saveSession(UserProfile("u1", "Test", "user@example.test"), "session")
        val dao = FakeCartDao()
        val item = CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        dao.upsertCartItem(item)
        val clearingCart = CompletableDeferred<Unit>()
        dao.beforeClear = {
            clearingCart.complete(Unit)
            awaitCancellation()
        }
        val orders = PendingCheckoutOrders()
        fun openCheckout() =
            CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, orders)
        val vm = openCheckout()
        vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        val jobsBeforeSubmission = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
        vm.confirmOrder()
        runCurrent()
        assertTrue(clearingCart.isCompleted)
        assertEquals(1, api.orders.size)
        assertEquals(listOf(item), dao.itemsFlow.value)
        assertEquals(CheckoutUiState.OrderSubmitting, vm.uiState.value)

        val submission = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeSubmission }
        submission.cancel()
        advanceUntilIdle()
        assertTrue(submission.isCancelled)
        val confirmed = vm.uiState.value as CheckoutUiState.OrderSuccess
        assertEquals(api.orders.values.single().orderId, confirmed.orderResult.orderId)
        assertEquals(listOf(item), dao.itemsFlow.value)
        vm.retry()
        vm.confirmOrder()
        vm.requestQuote(sampleAddress)
        assertEquals(1, api.orderRequestCount)

        vm.viewModelScope.cancel()
        dao.beforeClear = {}
        val reopened = openCheckout()
        advanceUntilIdle()
        assertEquals(confirmed, reopened.uiState.value)
        assertTrue(dao.itemsFlow.value.isEmpty())
        assertEquals(1, api.quoteRequests)
        assertEquals(1, api.orderRequestCount)
    }

    @Test
    fun orderResponseAfterUserSwitchKeepsConfirmationOnlyForOriginalSession() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService()
        val responseAllowed = CompletableDeferred<Unit>()
        api.beforeOrderResponse = { responseAllowed.await() }
        val storage = FakeSessionStorage()
        val owner = UserProfile("u1", "Original User", "owner@example.test")
        val otherUser = UserProfile("u2", "Other User", "other@example.test", address = "Other user's address")
        storage.saveSession(owner, "original-session")
        val dao = FakeCartDao()
        val item = CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        dao.upsertCartItem(item)
        var cartClearCount = 0
        dao.beforeClear = { cartClearCount++ }
        val orders = PendingCheckoutOrders()
        fun openCheckout() =
            CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, orders)

        val vm = openCheckout()
        vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        vm.confirmOrder()
        runCurrent()
        val originalEntry = requireNotNull(orders.get(owner.id))
        val createdOrder = api.orders.getValue(originalEntry.key)
        assertNull(originalEntry.confirmed)
        assertEquals(CheckoutUiState.OrderSubmitting, vm.uiState.value)

        storage.saveSession(otherUser, "other-session")
        val statesAfterSwitch = mutableListOf<CheckoutUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect { statesAfterSwitch += it }
        }
        responseAllowed.complete(Unit)
        advanceUntilIdle()

        assertSame(originalEntry, orders.get(owner.id))
        val confirmed = requireNotNull(originalEntry.confirmed)
        assertEquals(createdOrder.orderId, confirmed.orderId)
        assertEquals(createdOrder.orderReference, confirmed.orderReference)
        assertFalse(originalEntry.submitting)
        assertEquals(listOf(item), dao.itemsFlow.value)
        assertEquals(0, cartClearCount)

        val safeError = CheckoutUiState.Error(
            message = "Your session changed during checkout. Check Order History before trying again."
        )
        assertEquals(listOf(CheckoutUiState.OrderSubmitting, safeError), statesAfterSwitch)
        vm.confirmOrder()
        vm.retry()
        assertEquals(
            ShippingAddress(otherUser.fullName, "", "", otherUser.address),
            (vm.uiState.value as CheckoutUiState.AddressForm).shippingAddress
        )
        vm.confirmOrder()
        assertNull(orders.get(otherUser.id))
        assertEquals(1, api.orderRequestCount)

        storage.saveSession(owner, "original-session")
        val recovered = openCheckout()
        advanceUntilIdle()
        assertEquals(CheckoutUiState.OrderSuccess(confirmed), recovered.uiState.value)
        assertTrue(dao.itemsFlow.value.isEmpty())
        assertEquals(1, cartClearCount)
        assertEquals(1, api.quoteRequests)
        assertEquals(1, api.orderRequestCount)
        assertEquals(1, api.orders.size)
    }

    @Test
    fun changedTokenDuringCancelledCartCleanupCannotSeeOrReplayConfirmedOrder() = runTest(testDispatcher) {
        val api = FakeCheckoutApiService()
        val storage = FakeSessionStorage()
        val owner = UserProfile("u1", "Original User", "owner@example.test")
        storage.saveSession(owner, "original-session")
        val dao = FakeCartDao()
        val item = CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "",
            price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        dao.upsertCartItem(item)
        val clearingCart = CompletableDeferred<Unit>()
        var cartClearCount = 0
        dao.beforeClear = {
            cartClearCount++
            clearingCart.complete(Unit)
            awaitCancellation()
        }
        val orders = PendingCheckoutOrders()
        fun openCheckout() =
            CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, orders)

        val vm = openCheckout()
        vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        val jobsBeforeSubmission = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
        vm.confirmOrder()
        runCurrent()
        assertTrue(clearingCart.isCompleted)
        assertEquals(CheckoutUiState.OrderSubmitting, vm.uiState.value)
        val originalEntry = requireNotNull(orders.get(owner.id))
        val confirmed = requireNotNull(originalEntry.confirmed)
        assertEquals(api.orders.getValue(originalEntry.key).orderId, confirmed.orderId)

        storage.saveSession(owner, "replacement-session")
        val statesAfterSwitch = mutableListOf<CheckoutUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect { statesAfterSwitch += it }
        }
        val submission = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeSubmission }
        submission.cancel()
        advanceUntilIdle()

        val safeError = CheckoutUiState.Error(
            message = "Your session changed during checkout. Check Order History before trying again."
        )
        assertTrue(submission.isCancelled)
        assertEquals(listOf(CheckoutUiState.OrderSubmitting, safeError), statesAfterSwitch)
        assertSame(originalEntry, orders.get(owner.id))
        assertEquals(confirmed, originalEntry.confirmed)
        assertFalse(originalEntry.submitting)
        assertEquals(listOf(item), dao.itemsFlow.value)
        assertEquals(1, cartClearCount)

        val reopenedInOtherSession = openCheckout()
        advanceUntilIdle()
        val hiddenOrder = CheckoutUiState.Error(
            message = "An earlier order could not be verified in this session. Check Order History."
        )
        assertEquals(hiddenOrder, reopenedInOtherSession.uiState.value)
        reopenedInOtherSession.retry()
        reopenedInOtherSession.confirmOrder()
        advanceUntilIdle()
        assertEquals(hiddenOrder, reopenedInOtherSession.uiState.value)
        assertEquals(1, api.orderRequestCount)
        assertEquals(1, cartClearCount)

        storage.saveSession(owner, "original-session")
        dao.beforeClear = { cartClearCount++ }
        val recovered = openCheckout()
        advanceUntilIdle()
        assertEquals(CheckoutUiState.OrderSuccess(confirmed), recovered.uiState.value)
        assertTrue(dao.itemsFlow.value.isEmpty())
        assertEquals(2, cartClearCount)
        assertEquals(1, api.quoteRequests)
        assertEquals(1, api.orderRequestCount)
        assertEquals(1, api.orders.size)
    }

    private class SessionRaceCheckout {
        val api = FakeCheckoutApiService()
        val owner = UserProfile("u1", "Original User", "owner@example.test")
        val nextUser = UserProfile("u2", "Next User", "next@example.test")
        val storage = FakeSessionStorage().apply { saveSession(owner, "owner-session") }
        val dao = FakeCartDao()
        val item = CartEntity("item", "product", "Test product", "", 100.0, null, 1, "", "", 1L)
        val pending = PendingCheckoutOrders()
        val vm = CheckoutViewModel(CheckoutRepository(api, storage, Gson()), CartRepository(dao), storage, pending)

        fun switchUser() = storage.saveSession(nextUser, "next-session")
    }

    @Test
    fun sessionChangeWhileReadingCartPreventsOrderSubmission() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.vm.requestQuote(sampleAddress)
        advanceUntilIdle()

        val readCart = CompletableDeferred<Unit>()
        checkout.dao.beforeCheckoutCartRead = { readCart.await() }
        checkout.vm.confirmOrder()
        runCurrent()
        assertEquals(CheckoutUiState.OrderSubmitting, checkout.vm.uiState.value)

        checkout.switchUser()
        runCurrent()
        assertEquals(sessionChanged, checkout.vm.uiState.value)
        readCart.complete(Unit)
        advanceUntilIdle()

        assertEquals(sessionChanged, checkout.vm.uiState.value)
        assertEquals(0, checkout.api.orderRequestCount)
        assertNull(checkout.pending.get(checkout.owner.id))
        assertEquals(listOf(checkout.item), checkout.dao.itemsFlow.value)
    }

    @Test
    fun lateQuoteCannotReplaceNewSessionQuoteOrExposeOldAddress() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        val oldQuote = CompletableDeferred<Unit>()
        checkout.api.beforeQuoteResponse = { if (checkout.api.quoteRequests == 1) oldQuote.await() }
        checkout.vm.requestQuote(sampleAddress)
        runCurrent()
        assertEquals(CheckoutUiState.QuoteLoading, checkout.vm.uiState.value)

        checkout.switchUser()
        runCurrent()
        assertEquals(sessionChanged, checkout.vm.uiState.value)
        checkout.vm.confirmOrder()
        checkout.vm.requestQuote(sampleAddress)
        assertEquals(sessionChanged, checkout.vm.uiState.value)
        assertEquals(1, checkout.api.quoteRequests)
        checkout.vm.retry()
        val newAddress = sampleAddress.copy(fullName = checkout.nextUser.fullName, addressLine = "New address")
        checkout.vm.requestQuote(newAddress, deliveryMethod = "EXPRESS")
        advanceUntilIdle()
        val currentQuote = checkout.vm.uiState.value as CheckoutUiState.QuoteSuccess
        assertEquals(newAddress, currentQuote.shippingAddress)
        assertEquals("quote_test_express_2", currentQuote.quote.quoteId)

        oldQuote.complete(Unit)
        advanceUntilIdle()
        assertEquals(currentQuote, checkout.vm.uiState.value)
        assertEquals(0, checkout.api.orderRequestCount)
    }

    @Test
    fun abandonedQuoteCannotReopenTheSummaryAfterReturningToAddress() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        val oldQuote = CompletableDeferred<Unit>()
        checkout.api.beforeQuoteResponse = { oldQuote.await() }
        checkout.vm.requestQuote(sampleAddress)
        runCurrent()
        assertEquals(CheckoutUiState.QuoteLoading, checkout.vm.uiState.value)

        checkout.vm.backToAddress()
        val addressForm = checkout.vm.uiState.value as CheckoutUiState.AddressForm
        oldQuote.complete(Unit)
        advanceUntilIdle()

        assertEquals(addressForm, checkout.vm.uiState.value)
        assertEquals(0, checkout.api.orderRequestCount)
    }

    @Test
    fun returningToTheSameCredentialsDoesNotReviveAnEarlierQuote() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        val oldQuote = CompletableDeferred<Unit>()
        checkout.api.beforeQuoteResponse = { oldQuote.await() }
        checkout.vm.requestQuote(sampleAddress)
        runCurrent()
        assertEquals(CheckoutUiState.QuoteLoading, checkout.vm.uiState.value)

        checkout.storage.clearSession()
        checkout.storage.saveSession(checkout.owner, "owner-session")
        oldQuote.complete(Unit)
        advanceUntilIdle()

        assertEquals(sessionChanged, checkout.vm.uiState.value)
        assertEquals(1, checkout.api.quoteRequests)
        assertEquals(0, checkout.api.orderRequestCount)
    }

    @Test
    fun lateUnauthorizedQuoteDoesNotClearNewSession() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.api.quoteShouldSucceed = false
        checkout.api.quoteErrorCode = "UNAUTHORIZED"
        val oldQuote = CompletableDeferred<Unit>()
        checkout.api.beforeQuoteResponse = { oldQuote.await() }
        checkout.vm.requestQuote(sampleAddress)
        runCurrent()

        checkout.switchUser()
        oldQuote.complete(Unit)
        advanceUntilIdle()

        assertEquals(sessionChanged, checkout.vm.uiState.value)
        assertEquals(checkout.nextUser.id, checkout.storage.getUserProfile()?.id)
        assertEquals("next-session", checkout.storage.getToken())
    }

    @Test
    fun invalidatedSessionAndCancelledUnconfirmedOrderLeaveSafeState() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        checkout.api.beforeOrderConfirmation = { awaitCancellation() }
        val jobsBeforeSubmission = checkout.vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
        checkout.vm.confirmOrder()
        runCurrent()
        assertEquals(CheckoutUiState.OrderSubmitting, checkout.vm.uiState.value)
        val submission = checkout.vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeSubmission }

        checkout.storage.clearSession()
        submission.cancel()
        advanceUntilIdle()

        assertTrue(submission.isCancelled)
        assertEquals(sessionChanged, checkout.vm.uiState.value)
        val entry = requireNotNull(checkout.pending.get(checkout.owner.id))
        assertNull(entry.confirmed)
        assertTrue(entry.uncertain)
        assertFalse(entry.submitting)
        assertTrue(checkout.api.orders.isEmpty())
        assertEquals(1, checkout.api.orderRequestCount)
        assertEquals(listOf(checkout.item), checkout.dao.itemsFlow.value)
    }

    @Test
    fun cartFailureKeepsConfirmedOrderAndRetryOnlyRepeatsLocalCleanup() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        checkout.dao.beforeClear = { throw IllegalStateException("Room write failed") }

        checkout.vm.confirmOrder()
        advanceUntilIdle()

        val confirmed = checkout.vm.uiState.value as CheckoutUiState.OrderSuccess
        assertTrue(confirmed.canRetryCartCleanup)
        assertEquals(confirmed.orderResult, checkout.pending.get(checkout.owner.id)?.confirmed)
        assertEquals(checkout.api.orders.values.single().orderId, confirmed.orderResult.orderId)
        assertEquals(listOf(checkout.item), checkout.dao.itemsFlow.value)
        assertEquals(1, checkout.api.orderRequestCount)

        checkout.dao.beforeClear = {}
        checkout.vm.retryCartCleanup()
        checkout.vm.retryCartCleanup()
        advanceUntilIdle()

        assertEquals(CheckoutUiState.OrderSuccess(confirmed.orderResult), checkout.vm.uiState.value)
        assertNull(checkout.pending.get(checkout.owner.id))
        assertTrue(checkout.dao.itemsFlow.value.isEmpty())
        assertEquals(1, checkout.api.orderRequestCount)
        assertEquals(1, checkout.api.orders.size)
    }

    @Test
    fun queuedCleanupCannotDeleteAnIdenticalCartAfterSessionSwitch() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        val allowCleanup = CompletableDeferred<Unit>()
        checkout.dao.beforeClear = { allowCleanup.await() }

        checkout.vm.confirmOrder()
        runCurrent()
        assertEquals(1, checkout.api.orders.size)
        assertEquals(CheckoutUiState.OrderSubmitting, checkout.vm.uiState.value)
        checkout.switchUser()
        // The next account uses even the same variant and snapshot values in the shared table.
        checkout.dao.clearCart()
        checkout.dao.upsertCartItem(checkout.item)
        allowCleanup.complete(Unit)
        advanceUntilIdle()

        assertEquals(sessionChanged, checkout.vm.uiState.value)
        assertEquals(listOf(checkout.item), checkout.dao.itemsFlow.value)
        assertEquals(checkout.api.orders.values.single().orderId, checkout.pending.get(checkout.owner.id)?.confirmed?.orderId)
        assertEquals(1, checkout.api.orderRequestCount)
    }

    @Test
    fun checkoutCleanupPreservesCartEditedWhileWaitingForTheDatabase() = runTest(testDispatcher) {
        val checkout = SessionRaceCheckout()
        checkout.dao.upsertCartItem(checkout.item)
        checkout.vm.requestQuote(sampleAddress)
        advanceUntilIdle()
        val allowCleanup = CompletableDeferred<Unit>()
        checkout.dao.beforeClear = { allowCleanup.await() }
        checkout.vm.confirmOrder()
        runCurrent()

        val edited = checkout.item.copy(quantity = 2)
        checkout.dao.updateCartItem(edited)
        allowCleanup.complete(Unit)
        advanceUntilIdle()

        assertTrue(checkout.vm.uiState.value is CheckoutUiState.OrderSuccess)
        assertEquals(listOf(edited), checkout.dao.itemsFlow.value)
        assertEquals(1, checkout.api.orderRequestCount)
    }

    private val sessionChanged = CheckoutUiState.Error(
        message = "Your session changed during checkout. Check Order History before trying again."
    )

    @Test
    fun confirmOrder_duplicateClick_isSafelyPrevented() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()

        // Call confirmOrder twice rapidly
        viewModel.confirmOrder()
        viewModel.confirmOrder()
        advanceUntilIdle()

        // Backend createOrder must have been called exactly once
        assertEquals(1, fakeApi.orderRequestCount)
    }

    // -------------------------------------------------------------
    // Target Verification 4: EXPRESS DELIVERY
    // -------------------------------------------------------------
    @Test
    fun deliveryMethod_standardAndExpress_sendsCorrectValuesAndAdoptsBackendFinancials() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        // 1. STANDARD Delivery Request
        viewModel.requestQuote(sampleAddress, deliveryMethod = "STANDARD")
        advanceUntilIdle()
        assertEquals("STANDARD", fakeApi.lastQuoteDeliveryMethod)

        val standardState = viewModel.uiState.value as CheckoutUiState.QuoteSuccess
        assertEquals("STANDARD", standardState.quote.deliveryMethod)
        assertEquals(50.0, standardState.quote.deliveryFee, 0.001) // Backend authoritative fee
        assertEquals(250.0, standardState.quote.finalTotal, 0.001) // Subtotal (200) + Fee (50)

        // 2. EXPRESS Delivery Request
        viewModel.requestQuote(sampleAddress, deliveryMethod = "EXPRESS")
        advanceUntilIdle()
        assertEquals("EXPRESS", fakeApi.lastQuoteDeliveryMethod)

        val expressState = viewModel.uiState.value as CheckoutUiState.QuoteSuccess
        assertEquals("EXPRESS", expressState.quote.deliveryMethod)
        assertEquals(100.0, expressState.quote.deliveryFee, 0.001) // Backend authoritative fee
        assertEquals(300.0, expressState.quote.finalTotal, 0.001) // Subtotal (200) + Fee (100)
    }

    @Test
    fun confirmOrder_withValidQuote_createsOrderAndClearsCart() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService()
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_123")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value is CheckoutUiState.QuoteSuccess)

        // Confirm order
        viewModel.confirmOrder()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is CheckoutUiState.OrderSuccess)
        val successState = state as CheckoutUiState.OrderSuccess
        assertEquals("ord_test_999", successState.orderResult.orderId)
        assertEquals("AVN-TEST-999", successState.orderResult.orderReference)

        // Verify cart is cleared after order creation
        assertTrue(fakeDao.itemsFlow.value.isEmpty())
        assertNotNull(fakeApi.lastIdempotencyKey)
    }

    @Test
    fun requestQuote_when401Unauthorized_clearsLocalSession() = runTest(testDispatcher) {
        val fakeApi = FakeCheckoutApiService(
            quoteShouldSucceed = false,
            quoteErrorCode = "UNAUTHORIZED",
            quoteErrorMessage = "Invalid or revoked token."
        )
        val fakeStorage = FakeSessionStorage()
        fakeStorage.saveSession(UserProfile(id = "u1", fullName = "User", email = "u@a.com"), "tok_invalid")
        val fakeDao = FakeCartDao()
        fakeDao.upsertCartItem(
            CartEntity(id = "p1", productId = "prod_1", title = "Sneakers", imageUrl = "", price = 100.0, discountPrice = null, quantity = 2, selectedSize = "42", selectedColor = "Black")
        )
        val cartRepo = CartRepository(fakeDao)
        val checkoutRepo = CheckoutRepository(fakeApi, fakeStorage, Gson())
        val viewModel = CheckoutViewModel(checkoutRepo, cartRepo, fakeStorage, PendingCheckoutOrders())

        viewModel.requestQuote(sampleAddress)
        advanceUntilIdle()

        // 401 must clear session in storage
        assertFalse(fakeStorage.isLoggedIn.value)
        assertNull(fakeStorage.getToken())
    }
}
