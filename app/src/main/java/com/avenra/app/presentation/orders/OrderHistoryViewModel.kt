package com.avenra.app.presentation.orders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.repository.OrderHistoryRepository
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.presentation.util.toDisplayMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class OrderHistoryViewModel @Inject constructor(
    private val repository: OrderHistoryRepository
) : ViewModel() {
    private val _uiState = MutableStateFlow<OrderHistoryUiState>(OrderHistoryUiState.Loading)
    val uiState = _uiState.asStateFlow()
    private var request: Job? = null

    init {
        viewModelScope.launch {
            repository.sessionRevision.collect { loadOrders() }
        }
    }

    fun retry() {
        if (_uiState.value is OrderHistoryUiState.Error) loadOrders()
    }

    private fun loadOrders() {
        request?.cancel()
        val session = repository.sessionIdentity()
        _uiState.value = OrderHistoryUiState.Loading
        request = viewModelScope.launch {
            val result = repository.getOrderHistory(session) ?: return@launch
            if (repository.sessionIdentity() != session) return@launch
            _uiState.value = when (result) {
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
}
