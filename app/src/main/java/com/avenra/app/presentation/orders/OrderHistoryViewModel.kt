package com.avenra.app.presentation.orders

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.session.UserSessionStorage
import com.avenra.app.data.repository.OrderHistoryRepository
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.presentation.util.toDisplayMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class OrderHistoryViewModel(private val repository: OrderHistoryRepository) : ViewModel() {
    private val _uiState = MutableStateFlow<OrderHistoryUiState>(OrderHistoryUiState.Loading)
    val uiState = _uiState.asStateFlow()
    private var request: Job? = null

    init {
        viewModelScope.launch {
            repository.currentUser.map { it?.id }.distinctUntilChanged().collect {
                request?.cancel()
                loadOrders()
            }
        }
    }

    fun retry() {
        if (_uiState.value is OrderHistoryUiState.Error) loadOrders()
    }

    private fun loadOrders() {
        _uiState.value = OrderHistoryUiState.Loading
        request = viewModelScope.launch {
            _uiState.value = when (val result = repository.getOrderHistory()) {
                is NetworkResult.Success -> if (result.data.isEmpty()) {
                    OrderHistoryUiState.Empty
                } else {
                    OrderHistoryUiState.Success(result.data)
                }
                is NetworkResult.Error -> OrderHistoryUiState.Error(
                    if (result.error == DataError.Unauthorized) "Please sign in again to view your orders."
                    else result.error.toDisplayMessage()
                )
            }
        }
    }

    class Factory(context: Context) : ViewModelProvider.Factory {
        private val appContext = context.applicationContext

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val storage = UserSessionStorage.getInstance(appContext)
            return OrderHistoryViewModel(OrderHistoryRepository(storage)) as T
        }
    }
}
