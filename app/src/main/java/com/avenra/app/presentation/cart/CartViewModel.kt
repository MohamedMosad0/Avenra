package com.avenra.app.presentation.cart

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.repository.CartRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class CartViewModel @Inject constructor(
    private val repository: CartRepository
) : ViewModel() {

    val uiState: StateFlow<CartUiState> = repository.cartItems
        .map { items ->
            if (items.isEmpty()) {
                CartUiState.Empty
            } else {
                val subtotal = items.sumOf { it.itemSubtotal }
                val formattedSubtotal = "EGP %.2f".format(subtotal)
                CartUiState.Success(
                    items = items,
                    subtotal = subtotal,
                    formattedSubtotal = formattedSubtotal
                )
            }
        }
        .catch { error ->
            emit(CartUiState.Error(error.message ?: "Failed to load cart items."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = CartUiState.Loading
        )

    val cartCount: StateFlow<Int> = repository.cartCount
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 0
        )

    fun updateQuantity(cartItemId: String, newQuantity: Int) {
        viewModelScope.launch {
            repository.updateQuantity(cartItemId, newQuantity)
        }
    }

    fun removeItem(cartItemId: String) {
        viewModelScope.launch {
            repository.removeItem(cartItemId)
        }
    }

    fun clearCart() {
        viewModelScope.launch {
            repository.clearCart()
        }
    }
}
