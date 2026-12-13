package com.avenra.app.presentation.orders

import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.api.NetworkModule
import com.avenra.app.data.remote.dto.OrderHistoryDto
import com.avenra.app.data.remote.dto.OrderHistoryResponseDto
import com.avenra.app.data.repository.OrderHistoryRepository
import com.avenra.app.domain.model.OrderHistoryItem
import com.avenra.app.domain.model.UserProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class OrderHistoryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val session = TestSession()
    private val order = OrderHistoryDto("id", "AVN-123456", "2026-12-01T12:00:00Z", "CONFIRMED", 155.5, "EGP")
    private var calls = 0
    private lateinit var viewModel: OrderHistoryViewModel

    @Before fun setup() = Dispatchers.setMain(dispatcher)

    @After fun cleanup() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private fun start(fetch: suspend () -> List<OrderHistoryDto>) {
        val api = object : ApiService by NetworkModule.apiService {
            override suspend fun getOrderHistory(token: String): OrderHistoryResponseDto {
                assertEquals("Bearer test-session", token)
                calls++
                return OrderHistoryResponseDto(fetch())
            }
        }
        viewModel = OrderHistoryViewModel(OrderHistoryRepository(session, api))
    }

    @Test fun loadingUntilResponseThenDisplaysSummary() = runTest(dispatcher) {
        val response = CompletableDeferred<List<OrderHistoryDto>>()
        start { response.await() }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(OrderHistoryUiState.Loading, viewModel.uiState.value)
        response.complete(listOf(order))
        runCurrent()
        val success = viewModel.uiState.value as OrderHistoryUiState.Success
        assertEquals(
            OrderHistoryItem("id", "AVN-123456", Instant.parse(order.createdAt), "CONFIRMED", 155.5, "EGP"),
            success.orders.single()
        )
    }

    @Test fun noOrdersShowsEmptyState() = runTest(dispatcher) {
        start { emptyList() }
        runCurrent()
        assertEquals(OrderHistoryUiState.Empty, viewModel.uiState.value)
    }

    @Test fun apiFailureAllowsOneRetryAtATime() = runTest(dispatcher) {
        start {
            if (calls == 1) throw HttpException(Response.error<Any>(503, "{}".toResponseBody()))
            listOf(order)
        }
        runCurrent()
        assertTrue((viewModel.uiState.value as OrderHistoryUiState.Error).message.contains("503"))
        viewModel.retry()
        viewModel.retry()
        assertEquals(OrderHistoryUiState.Loading, viewModel.uiState.value)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(viewModel.uiState.value is OrderHistoryUiState.Success)
    }

    @Test fun endedSessionRemovesHistoryWithoutAnotherRequest() = runTest(dispatcher) {
        start { listOf(order) }
        runCurrent()
        assertTrue(viewModel.uiState.value is OrderHistoryUiState.Success)
        session.clearSession()
        runCurrent()
        assertTrue(viewModel.uiState.value is OrderHistoryUiState.Error)
        assertEquals(1, calls)
    }

    private class TestSession : SessionStorage {
        override val currentUser = MutableStateFlow<UserProfile?>(UserProfile("owner", "Test", ""))
        override val isLoggedIn = MutableStateFlow(true)
        override fun getToken() = if (isLoggedIn.value) "test-session" else null
        override fun getUserProfile() = currentUser.value
        override fun saveSession(user: UserProfile, token: String) = error("Unexpected session write")
        override fun clearSession() {
            isLoggedIn.value = false
            currentUser.value = null
        }
    }
}
