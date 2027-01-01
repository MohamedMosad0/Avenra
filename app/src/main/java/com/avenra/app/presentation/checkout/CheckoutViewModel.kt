package com.avenra.app.presentation.checkout

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.repository.CartRepository
import com.avenra.app.data.repository.CheckoutApiException
import com.avenra.app.data.repository.CheckoutRepository
import com.avenra.app.domain.model.ShippingAddress
import com.avenra.app.presentation.checkout.PendingCheckoutOrders.Entry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

@HiltViewModel
class CheckoutViewModel @Inject constructor(
    private val checkoutRepository: CheckoutRepository,
    private val cartRepository: CartRepository,
    private val sessionStorage: SessionStorage,
    private val pendingOrders: PendingCheckoutOrders
) : ViewModel() {

    private val _uiState = MutableStateFlow<CheckoutUiState>(
        pendingState() ?: CheckoutUiState.AddressForm(shippingAddress = buildInitialAddress())
    )
    val uiState: StateFlow<CheckoutUiState> = _uiState.asStateFlow()

    private var isSubmittingOrder = false

    init {
        val userId = sessionStorage.getUserProfile()?.id
        val entry = pendingOrders.get(userId)
        if (userId != null && entry?.confirmed != null && !entry.submitting) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                finishConfirmedOrder(userId, entry)
            }
        }
    }

    private fun pendingState(): CheckoutUiState? {
        val entry = pendingOrders.get(sessionStorage.getUserProfile()?.id) ?: return null
        if (entry.sessionToken != sessionStorage.getToken()) {
            return CheckoutUiState.Error(
                message = "An earlier order could not be verified in this session. Check Order History."
            )
        }
        entry.confirmed?.let { return CheckoutUiState.OrderSuccess(it) }
        return CheckoutUiState.Error(
            message = "The previous order is unconfirmed. Retry to check its result.",
            shippingAddress = entry.confirmation.shippingAddress,
            retryConfirmation = entry.confirmation
        )
    }

    private fun showPendingOrder(): Boolean {
        val state = pendingState() ?: return false
        _uiState.value = state
        return true
    }

    private fun buildInitialAddress(): ShippingAddress {
        val profile = sessionStorage.getUserProfile()
        return ShippingAddress(
            fullName = profile?.fullName.orEmpty(),
            phone = profile?.mobileNumber.orEmpty(),
            city = "",
            addressLine = profile?.address.orEmpty()
        )
    }

    fun requestQuote(address: ShippingAddress, deliveryMethod: String = "STANDARD") {
        if (isSubmittingOrder || uiState.value == CheckoutUiState.QuoteLoading ||
            uiState.value is CheckoutUiState.OrderSuccess || showPendingOrder()) return
        if (address.fullName.isBlank() || address.phone.isBlank() || address.city.isBlank() || address.addressLine.isBlank()) {
            _uiState.value = CheckoutUiState.AddressForm(
                shippingAddress = address,
                validationError = "All shipping address fields are required."
            )
            return
        }

        _uiState.value = CheckoutUiState.QuoteLoading
        viewModelScope.launch {
            val currentCartItems = cartRepository.cartItems.first()
            if (currentCartItems.isEmpty()) {
                _uiState.value = CheckoutUiState.Error(
                    message = "Your cart is empty.",
                    shippingAddress = address
                )
                return@launch
            }

            val result = checkoutRepository.requestQuote(currentCartItems, address, deliveryMethod)
            result.onSuccess { quote ->
                _uiState.value = CheckoutUiState.QuoteSuccess(
                    quote = quote,
                    shippingAddress = address
                )
            }.onFailure { error ->
                val msg = error.message ?: "Failed to generate quote"
                val code = (error as? CheckoutApiException)?.code
                _uiState.value = CheckoutUiState.Error(
                    message = msg,
                    isPriceChanged = code == "PRICE_CHANGED",
                    isOutOfStock = code == "OUT_OF_STOCK",
                    isExpired = code == "QUOTE_EXPIRED",
                    shippingAddress = address
                )
            }
        }
    }

    fun retry() {
        val error = uiState.value as? CheckoutUiState.Error ?: return
        val confirmation = error.retryConfirmation
        if (confirmation == null) {
            backToAddress(error.shippingAddress)
        } else {
            // A Retry from a stale screen must never start a new submission.
            val entry = pendingOrders.get(sessionStorage.getUserProfile()?.id)
            if (entry != null) submitOrder(confirmation) else backToAddress(error.shippingAddress)
        }
    }

    fun confirmOrder() {
        val confirmation = uiState.value as? CheckoutUiState.QuoteSuccess ?: return
        submitOrder(confirmation)
    }

    private fun submitOrder(confirmation: CheckoutUiState.QuoteSuccess) {
        if (isSubmittingOrder) return
        val userId = sessionStorage.getUserProfile()?.id
        val token = sessionStorage.getToken()
        if (userId == null || token.isNullOrBlank()) {
            _uiState.value = CheckoutUiState.Error(
                message = "No active session found.",
                shippingAddress = confirmation.shippingAddress
            )
            return
        }
        val previous = pendingOrders.get(userId)
        if (previous != null && (previous.sessionToken != token ||
                previous.confirmation != confirmation || previous.confirmed != null)
        ) {
            showPendingOrder()
            return
        }
        if (previous?.submitting == true) return

        isSubmittingOrder = true
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val entry = previous ?: Entry(token, confirmation, UUID.randomUUID().toString()).also {
                pendingOrders.put(userId, it)
            }
            entry.submitting = true
            _uiState.value = CheckoutUiState.OrderSubmitting
            try {
                if (entry.cart == null) entry.cart = cartRepository.cartItems.first()
                if (!isSameSession(userId, entry)) {
                    showPendingOrder()
                    return@launch
                }
                val result = checkoutRepository.createOrder(
                    quoteId = entry.confirmation.quote.quoteId,
                    address = entry.confirmation.shippingAddress,
                    idempotencyKey = entry.key
                )
                result.onSuccess { created ->
                    entry.confirmed = created
                    finishConfirmedOrder(userId, entry)
                }.onFailure { error ->
                    val apiError = error as? CheckoutApiException
                    val code = apiError?.code
                    // A rejected quote after a lost response cannot rule out an earlier order
                    // if the server lost or pruned its idempotency record.
                    val quoteRejected = apiError?.invalidQuote == true
                    val invalidQuote = quoteRejected && !entry.uncertain
                    if (invalidQuote) pendingOrders.resolve(userId) else entry.uncertain = true
                    if (!isSameSession(userId, entry)) {
                        _uiState.value = pendingState() ?: CheckoutUiState.Error(
                            message = "The session changed before the earlier order could be verified."
                        )
                        return@launch
                    }
                    val detail = error.message ?: "Failed to create order"
                    _uiState.value = CheckoutUiState.Error(
                        message = if (quoteRejected && !invalidQuote) {
                            "$detail The previous order could not be verified. Check Order History."
                        } else detail,
                        isPriceChanged = code == "PRICE_CHANGED",
                        isOutOfStock = code == "OUT_OF_STOCK",
                        isExpired = code == "QUOTE_EXPIRED",
                        shippingAddress = entry.confirmation.shippingAddress,
                        retryConfirmation = if (invalidQuote) null else entry.confirmation
                    )
                }
            } catch (cancelled: CancellationException) {
                if (entry.confirmed == null) {
                    entry.uncertain = true
                    if (isSameSession(userId, entry)) _uiState.value = entry.confirmation
                }
                throw cancelled
            } finally {
                entry.submitting = false
                isSubmittingOrder = false
            }
        }
    }

    private fun isSameSession(userId: String, entry: Entry): Boolean =
        sessionStorage.getUserProfile()?.id == userId && sessionStorage.getToken() == entry.sessionToken

    private suspend fun finishConfirmedOrder(userId: String, entry: Entry) {
        val order = requireNotNull(entry.confirmed)
        entry.submitting = true
        try {
            if (isSameSession(userId, entry)) {
                // A cart edited while Checkout was closed belongs to a later purchase.
                if (cartRepository.cartItems.first() == entry.cart && isSameSession(userId, entry)) {
                    cartRepository.clearCart()
                }
                if (isSameSession(userId, entry)) pendingOrders.resolve(userId)
            }
        } finally {
            entry.submitting = false
            if (isSameSession(userId, entry)) _uiState.value = CheckoutUiState.OrderSuccess(order)
        }
    }

    fun backToAddress(address: ShippingAddress? = null) {
        if (isSubmittingOrder || uiState.value is CheckoutUiState.OrderSuccess || showPendingOrder()) return
        val currentAddress = address ?: (uiState.value as? CheckoutUiState.QuoteSuccess)?.shippingAddress
            ?: (uiState.value as? CheckoutUiState.Error)?.shippingAddress
            ?: buildInitialAddress()
        _uiState.value = CheckoutUiState.AddressForm(shippingAddress = currentAddress)
    }
}
