package com.avenra.app.data.remote.api

import com.avenra.app.data.remote.dto.AuthResponseDto
import com.avenra.app.data.remote.dto.CategoriesResponseDto
import com.avenra.app.data.remote.dto.CheckoutQuoteRequestDto
import com.avenra.app.data.remote.dto.CheckoutQuoteResponseDto
import com.avenra.app.data.remote.dto.CreateOrderRequestDto
import com.avenra.app.data.remote.dto.HomeResponseDto
import com.avenra.app.data.remote.dto.OrderHistoryResponseDto
import com.avenra.app.data.remote.dto.OrderResponseDto
import com.avenra.app.data.remote.dto.ProductDetailResponseDto
import com.avenra.app.data.remote.dto.ProfileResponseDto
import com.avenra.app.data.remote.dto.ProductsResponseDto
import com.avenra.app.data.remote.dto.SignInRequestDto
import com.avenra.app.data.remote.dto.SignUpRequestDto

internal abstract class StubApiService : ApiService {
    override suspend fun signUp(request: SignUpRequestDto): AuthResponseDto = error("Unexpected signUp request")

    override suspend fun signIn(request: SignInRequestDto): AuthResponseDto = error("Unexpected signIn request")

    override suspend fun getProfile(token: String): ProfileResponseDto = error("Unexpected getProfile request")

    override suspend fun revokeSession(token: String): Unit = error("Unexpected revokeSession request")

    override suspend fun getHome(): HomeResponseDto = error("Unexpected getHome request")

    override suspend fun getCategories(): CategoriesResponseDto = error("Unexpected getCategories request")

    override suspend fun getProducts(
        categoryId: String?,
        query: String?
    ): ProductsResponseDto = error("Unexpected getProducts request")

    override suspend fun getProductById(productId: String): ProductDetailResponseDto = error("Unexpected getProductById request")

    override suspend fun createCheckoutQuote(
        token: String,
        request: CheckoutQuoteRequestDto
    ): CheckoutQuoteResponseDto = error("Unexpected createCheckoutQuote request")

    override suspend fun getOrderHistory(token: String): OrderHistoryResponseDto = error("Unexpected getOrderHistory request")

    override suspend fun createOrder(
        token: String,
        idempotencyKey: String,
        request: CreateOrderRequestDto
    ): OrderResponseDto = error("Unexpected createOrder request")
}
