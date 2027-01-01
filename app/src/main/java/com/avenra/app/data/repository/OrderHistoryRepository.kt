package com.avenra.app.data.repository

import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.api.BackendWarmingException
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.OrderHistoryItem
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant

class OrderHistoryRepository @Inject constructor(
    private val sessionStorage: SessionStorage,
    private val apiService: ApiService
) {
    val currentUser = sessionStorage.currentUser

    suspend fun getOrderHistory(): NetworkResult<List<OrderHistoryItem>> {
        val token = sessionStorage.getToken()
        if (token.isNullOrBlank()) return NetworkResult.Error(DataError.Unauthorized)

        return try {
            val response = apiService.getOrderHistory("Bearer $token")
            if (sessionStorage.getToken() != token) return NetworkResult.Error(DataError.Unauthorized)
            NetworkResult.Success(response.orders.map {
                OrderHistoryItem(
                    orderId = it.orderId,
                    orderReference = it.orderReference,
                    createdAt = Instant.parse(it.createdAt),
                    status = it.status,
                    finalTotal = it.finalTotal,
                    currency = it.currency
                )
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            val error = if (e.code() == 401) DataError.Unauthorized else DataError.Server(e.code())
            NetworkResult.Error(error, e)
        } catch (e: BackendWarmingException) {
            NetworkResult.Error(DataError.Warming, e)
        } catch (e: IOException) {
            NetworkResult.Error(DataError.Network, e)
        } catch (e: Exception) {
            NetworkResult.Error(DataError.Unknown(), e)
        }
    }
}
