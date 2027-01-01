package com.avenra.app.presentation.checkout

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.session.SessionIdentity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.sessionIdentity
import com.avenra.app.data.repository.CartRepository
import com.avenra.app.data.repository.CheckoutApiException
import com.avenra.app.data.repository.CheckoutRepository
import com.avenra.app.domain.model.ShippingAddress
import com.avenra.app.presentation.checkout.PendingCheckoutOrders.Entry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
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

    private var displayedSession = sessionStorage.sessionIdentity()
    private var quoteRequest = 0L
    private val _uiState = MutableStateFlow<CheckoutUiState>(
        pendingState(displayedSession) ?: CheckoutUiState.AddressForm(shippingAddress = buildInitialAddress())
    )
    val uiState: StateFlow<CheckoutUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            sessionStorage.sessionRevision.collect { updateSession() }
        }
        retryCartCleanup()
    }

    private fun pendingState(session: SessionIdentity): CheckoutUiState? {
        val entry = pendingOrders.get(session.userId) ?: return null
        if (entry.sessionToken != session.token) {
            return CheckoutUiState.Error(
                message = "An earlier order could not be verified in this session. Check Order History."
            )
        }
        entry.confirmed?.let { return CheckoutUiState.OrderSuccess(it, canRetryCartCleanup = !entry.submitting) }
        return CheckoutUiState.Error(
            message = "The previous order is unconfirmed. Retry to check its result.",
            shippingAddress = entry.confirmation.shippingAddress,
            retryConfirmation = entry.confirmation
        )
    }

    private fun updateSession(): Boolean {
        val current = sessionStorage.sessionIdentity()
        if (current == displayedSession) return false

        displayedSession = current
        val currentOrder = pendingState(current) as? CheckoutUiState.OrderSuccess
        _uiState.value = currentOrder ?: CheckoutUiState.Error(
            message = "Your session changed during checkout. Check Order History before trying again."
        )
        return true
    }

    private fun canPublish(session: SessionIdentity): Boolean {
        updateSession()
        return session == displayedSession
    }

    private fun showPendingOrder(): Boolean {
        val state = pendingState(displayedSession) ?: return false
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
        if (updateSession()) return
        val state = uiState.value
        if (state == CheckoutUiState.OrderSubmitting || state == CheckoutUiState.QuoteLoading ||
            state is CheckoutUiState.OrderSuccess ||
            (state is CheckoutUiState.Error && state.shippingAddress == null) || showPendingOrder()
        ) return
        if (address.fullName.isBlank() || address.phone.isBlank() || address.city.isBlank() || address.addressLine.isBlank()) {
            _uiState.value = CheckoutUiState.AddressForm(
                shippingAddress = address,
                validationError = "All shipping address fields are required."
            )
            return
        }

        val session = displayedSession
        val request = ++quoteRequest
        _uiState.value = CheckoutUiState.QuoteLoading
        viewModelScope.launch {
            try {
                val currentCartItems = cartRepository.cartItems.first()
                ensureActive()
                if (!canPublish(session) || quoteRequest != request) return@launch
                val result = if (currentCartItems.isEmpty()) {
                    Result.failure(IllegalStateException("Your cart is empty."))
                } else {
                    checkoutRepository.requestQuote(currentCartItems, address, deliveryMethod, session)
                }
                ensureActive()
                if (!canPublish(session) || quoteRequest != request) return@launch
                result.onSuccess { quote ->
                    _uiState.value = CheckoutUiState.QuoteSuccess(quote, address)
                }.onFailure { error ->
                    val code = (error as? CheckoutApiException)?.code
                    _uiState.value = CheckoutUiState.Error(
                        message = error.message ?: "Failed to generate quote",
                        isPriceChanged = code == "PRICE_CHANGED",
                        isOutOfStock = code == "OUT_OF_STOCK",
                        isExpired = code == "QUOTE_EXPIRED",
                        shippingAddress = address
                    )
                }
            } catch (cancelled: CancellationException) {
                if (canPublish(session) && quoteRequest == request) {
                    _uiState.value = CheckoutUiState.AddressForm(address)
                }
                throw cancelled
            } catch (_: Exception) {
                if (canPublish(session) && quoteRequest == request) {
                    _uiState.value = CheckoutUiState.Error(
                        message = "Unable to read your cart. Please try again.",
                        shippingAddress = address
                    )
                }
            }
        }
    }

    fun retry() {
        if (updateSession()) return
        val error = uiState.value as? CheckoutUiState.Error ?: return
        val confirmation = error.retryConfirmation
        // Retry from a stale screen must never start a new submission.
        if (confirmation != null && pendingOrders.get(displayedSession.userId) != null) {
            submitOrder(confirmation, displayedSession)
        } else {
            backToAddress()
        }
    }

    fun confirmOrder() {
        if (updateSession()) return
        val confirmation = uiState.value as? CheckoutUiState.QuoteSuccess ?: return
        submitOrder(confirmation, displayedSession)
    }

    private fun submitOrder(confirmation: CheckoutUiState.QuoteSuccess, session: SessionIdentity) {
        val userId = session.userId
        val token = session.token
        if (userId == null || token.isNullOrBlank()) {
            _uiState.value = CheckoutUiState.Error(message = "No active session found.")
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

        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val entry = previous ?: Entry(token, confirmation, UUID.randomUUID().toString()).also {
                pendingOrders.put(userId, it)
            }
            var requestStarted = false
            entry.submitting = true
            _uiState.value = CheckoutUiState.OrderSubmitting
            try {
                if (entry.cart == null) {
                    entry.cart = try {
                        cartRepository.checkoutCartSnapshot()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (canPublish(session)) {
                            _uiState.value = CheckoutUiState.Error(
                                message = "Unable to read your cart. Please try again.",
                                shippingAddress = confirmation.shippingAddress,
                                retryConfirmation = previous?.confirmation
                            )
                        }
                        return@launch
                    }
                }
                ensureActive()
                if (!canPublish(session)) return@launch

                requestStarted = true
                val result = checkoutRepository.createOrder(
                    quoteId = entry.confirmation.quote.quoteId,
                    address = entry.confirmation.shippingAddress,
                    idempotencyKey = entry.key,
                    session = session
                )
                result.onSuccess { created ->
                    entry.confirmed = created
                    finishConfirmedOrder(userId, entry, session)
                }.onFailure { error ->
                    val apiError = error as? CheckoutApiException
                    val code = apiError?.code
                    // A rejected quote after a lost response cannot rule out an earlier order
                    // if the server lost or pruned its idempotency record.
                    val quoteRejected = apiError?.invalidQuote == true
                    val invalidQuote = quoteRejected && !entry.uncertain
                    if (invalidQuote) pendingOrders.resolve(userId) else entry.uncertain = true
                    if (!canPublish(session)) return@launch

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
                    if (requestStarted) entry.uncertain = true
                    if (canPublish(session)) _uiState.value = entry.confirmation
                }
                throw cancelled
            } finally {
                entry.submitting = false
                if (!requestStarted && previous == null) pendingOrders.resolve(userId)
            }
        }
    }

    fun retryCartCleanup() {
        if (updateSession()) return
        val session = displayedSession
        val userId = session.userId ?: return
        val entry = pendingOrders.get(userId) ?: return
        if (entry.sessionToken == session.token && entry.confirmed != null && !entry.submitting) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                finishConfirmedOrder(userId, entry, session)
            }
        }
    }

    private suspend fun finishConfirmedOrder(userId: String, entry: Entry, session: SessionIdentity) {
        val order = requireNotNull(entry.confirmed)
        entry.submitting = true
        var cleanupFailed = false
        try {
            if (canPublish(session)) {
                entry.cart?.let { cartRepository.clearPurchasedCart(it, sessionStorage, session) }
                if (canPublish(session)) pendingOrders.resolve(userId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cleanupFailed = true
        } finally {
            entry.submitting = false
            if (canPublish(session)) {
                _uiState.value = CheckoutUiState.OrderSuccess(order, canRetryCartCleanup = cleanupFailed)
            }
        }
    }

    fun backToAddress() {
        if (updateSession() || uiState.value == CheckoutUiState.OrderSubmitting ||
            uiState.value is CheckoutUiState.OrderSuccess || showPendingOrder()
        ) return
        val currentAddress = (uiState.value as? CheckoutUiState.QuoteSuccess)?.shippingAddress
            ?: (uiState.value as? CheckoutUiState.Error)?.shippingAddress
            ?: buildInitialAddress()
        quoteRequest++
        _uiState.value = CheckoutUiState.AddressForm(shippingAddress = currentAddress)
    }
}
