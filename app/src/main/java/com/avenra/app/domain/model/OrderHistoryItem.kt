package com.avenra.app.domain.model

import java.time.Instant

data class OrderHistoryItem(
    val orderId: String,
    val orderReference: String,
    val createdAt: Instant,
    val status: String,
    val finalTotal: Double,
    val currency: String
)
