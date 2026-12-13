package com.avenra.app.presentation.orders

import com.avenra.app.domain.model.OrderHistoryItem

sealed interface OrderHistoryUiState {
    data object Loading : OrderHistoryUiState
    data object Empty : OrderHistoryUiState
    data class Success(val orders: List<OrderHistoryItem>) : OrderHistoryUiState
    data class Error(val message: String) : OrderHistoryUiState
}
