package com.avenra.app.data.repository

import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.dto.CheckoutQuoteItemRequestDto
import com.avenra.app.data.remote.dto.CheckoutQuoteRequestDto
import com.avenra.app.data.remote.dto.CreateOrderRequestDto
import com.avenra.app.data.remote.dto.ShippingAddressDto
import com.avenra.app.data.local.session.SessionIdentity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.sessionIdentity
import com.avenra.app.data.local.session.ifCurrentSession
import com.avenra.app.domain.model.CartItem
import com.avenra.app.domain.model.CheckoutQuote
import com.avenra.app.domain.model.OrderResult
import com.avenra.app.domain.model.QuoteItemSnapshot
import com.avenra.app.domain.model.ShippingAddress
import com.google.gson.Gson
import com.google.gson.JsonObject
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.util.UUID

internal class CheckoutApiException(val code: String, detail: String) :
    Exception(if (code.isEmpty()) detail else "$code: $detail") {
    // The backend uses the general validation code when a quote no longer exists.
    val invalidQuote = code in setOf("QUOTE_EXPIRED", "PRICE_CHANGED", "OUT_OF_STOCK") ||
        (code == "VALIDATION_ERROR" && detail == "Invalid or unknown Quote ID.")
}

class CheckoutRepository @Inject constructor(
    private val apiService: ApiService,
    private val sessionStorage: SessionStorage,
    private val gson: Gson
) {
    internal suspend fun requestQuote(
        cartItems: List<CartItem>,
        address: ShippingAddress,
        deliveryMethod: String = "STANDARD",
        session: SessionIdentity = sessionStorage.sessionIdentity()
    ): Result<CheckoutQuote> {
        val token = session.token
            ?: return Result.failure(Exception("No active session found."))
        return try {
            val itemDtos = cartItems.map {
                CheckoutQuoteItemRequestDto(
                    productId = it.productId,
                    quantity = it.quantity
                )
            }
            val addressDto = address.toDto()
            val requestDto = CheckoutQuoteRequestDto(
                items = itemDtos,
                shippingAddress = addressDto,
                deliveryMethod = deliveryMethod
            )

            val response = apiService.createCheckoutQuote("Bearer $token", requestDto)
            val domainQuote = CheckoutQuote(
                quoteId = response.quoteId,
                items = response.items.map {
                    QuoteItemSnapshot(
                        productId = it.productId,
                        title = it.title,
                        unitPrice = it.unitPrice,
                        quantity = it.quantity,
                        totalPrice = it.totalPrice
                    )
                },
                itemSubtotal = response.itemSubtotal,
                discountTotal = response.discountTotal,
                deliveryFee = response.deliveryFee,
                finalTotal = response.finalTotal,
                currency = response.currency,
                quoteExpiry = response.quoteExpiry,
                deliveryMethod = response.deliveryMethod
            )
            Result.success(domainQuote)
        } catch (e: HttpException) {
            if (e.code() == 401) {
                sessionStorage.ifCurrentSession(session, sessionStorage::clearSession)
            }
            Result.failure(parseHttpError(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal suspend fun createOrder(
        quoteId: String,
        address: ShippingAddress,
        idempotencyKey: String = UUID.randomUUID().toString(),
        session: SessionIdentity = sessionStorage.sessionIdentity()
    ): Result<OrderResult> {
        val token = session.token
            ?: return Result.failure(Exception("No active session found."))
        return try {
            val addressDto = address.toDto()
            val requestDto = CreateOrderRequestDto(
                quoteId = quoteId,
                shippingAddress = addressDto,
                mockPaymentMethod = "CASH_ON_DELIVERY"
            )

            val response = apiService.createOrder(
                token = "Bearer $token",
                idempotencyKey = idempotencyKey,
                request = requestDto
            )

            val result = OrderResult(
                orderId = response.orderId,
                orderReference = response.orderReference,
                quoteId = response.quoteId,
                finalTotal = response.finalTotal,
                currency = response.currency,
                status = response.status,
                createdAt = response.createdAt
            )
            Result.success(result)
        } catch (e: HttpException) {
            if (e.code() == 401) {
                sessionStorage.ifCurrentSession(session, sessionStorage::clearSession)
            }
            Result.failure(parseHttpError(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun ShippingAddress.toDto(): ShippingAddressDto {
        return ShippingAddressDto(
            fullName = this.fullName,
            phone = this.phone,
            city = this.city,
            addressLine = this.addressLine
        )
    }

    private fun parseHttpError(e: HttpException): Exception {
        return try {
            val errorBody = e.response()?.errorBody()?.string()
            if (!errorBody.isNullOrEmpty()) {
                val json = gson.fromJson(errorBody, JsonObject::class.java)
                val code = json.get("code")?.asString ?: ""
                val message = json.get("message")?.asString ?: "Checkout failed"
                CheckoutApiException(code, message)
            } else {
                Exception("HTTP ${e.code()}: ${e.message()}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Exception("HTTP ${e.code()}: ${e.message()}")
        }
    }
}
