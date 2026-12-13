package com.avenra.app.data.remote.dto

import com.google.gson.annotations.SerializedName

data class OrderHistoryResponseDto(
    @SerializedName("orders") val orders: List<OrderHistoryDto>
)

data class OrderHistoryDto(
    @SerializedName("orderId") val orderId: String,
    @SerializedName("orderReference") val orderReference: String,
    @SerializedName("createdAt") val createdAt: String,
    @SerializedName("status") val status: String,
    @SerializedName("finalTotal") val finalTotal: Double,
    @SerializedName("currency") val currency: String
)
