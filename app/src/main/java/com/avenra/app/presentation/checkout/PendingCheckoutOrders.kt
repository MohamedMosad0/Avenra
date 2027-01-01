package com.avenra.app.presentation.checkout

import com.avenra.app.data.local.entity.CartEntity
import com.avenra.app.domain.model.OrderResult
import javax.inject.Inject
import javax.inject.Singleton

/** Shared by Checkout destinations in this process. Accessed from the main thread. */
@Singleton
class PendingCheckoutOrders @Inject constructor() {
    internal class Entry(
        val sessionToken: String,
        val confirmation: CheckoutUiState.QuoteSuccess,
        val key: String
    ) {
        var submitting = false
        var uncertain = false
        var cart: List<CartEntity>? = null
        var confirmed: OrderResult? = null
    }

    private val entries = mutableMapOf<String, Entry>()

    internal fun get(userId: String?) = userId?.let(entries::get)

    internal fun put(userId: String, entry: Entry) {
        entries[userId] = entry
    }

    internal fun resolve(userId: String) {
        entries.remove(userId)
    }
}
