package com.avenra.app.presentation.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.remote.api.BackendWarmupMonitor
import com.avenra.app.data.repository.CartRepository
import com.avenra.app.data.repository.HomeRepository
import com.avenra.app.data.repository.WishlistRepository
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.Product
import com.avenra.app.presentation.util.toDisplayMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: HomeRepository,
    private val cartRepository: CartRepository,
    private val wishlistRepository: WishlistRepository,
    private val warmupMonitor: BackendWarmupMonitor
) : ViewModel() {

    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        loadHomeData()
    }

    val cartCount: Flow<Int> = cartRepository.cartCount

    val wishlistProductIds: Flow<Set<String>> = wishlistRepository.wishlistProductIds

    fun addToCart(product: Product) {
        viewModelScope.launch {
            cartRepository.addToCart(
                product = product,
                quantity = 1
            )
        }
    }

    fun toggleWishlist(product: Product) {
        viewModelScope.launch {
            wishlistRepository.toggleWishlist(product)
        }
    }

    fun loadHomeData() {
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            _uiState.value = HomeUiState.Loading
            loadHomeDataOnce(afterWakeup = false)
        }
    }

    private suspend fun loadHomeDataOnce(afterWakeup: Boolean) {
        when (val result = repository.getHomeData()) {
            is NetworkResult.Success -> {
                _uiState.value = HomeUiState.Success(result.data)
            }
            is NetworkResult.Error -> {
                when {
                    result.error != DataError.Warming ->
                        _uiState.value = HomeUiState.Error(result.error.toDisplayMessage())
                    afterWakeup -> _uiState.value = HomeUiState.StillStarting
                    else -> waitAndReload()
                }
            }
        }
    }

    private suspend fun waitAndReload(forceRefresh: Boolean = false) {
        _uiState.value = HomeUiState.WakingUp(timedOut = false)
        val ready = try {
            warmupMonitor.awaitReady(forceRefresh)
        } catch (_: IOException) {
            _uiState.value = HomeUiState.Error(DataError.Network.toDisplayMessage())
            return
        }
        if (ready) {
            _uiState.value = HomeUiState.Loading
            loadHomeDataOnce(afterWakeup = true)
        } else {
            _uiState.value = HomeUiState.WakingUp(timedOut = true)
        }
    }

    fun retry() {
        if (loadJob?.isActive == true) return
        when (_uiState.value) {
            is HomeUiState.WakingUp, HomeUiState.StillStarting ->
                loadJob = viewModelScope.launch { waitAndReload(forceRefresh = true) }
            else -> loadHomeData()
        }
    }
}
