package com.avenra.app.data.repository

import com.avenra.app.data.local.session.SessionIdentity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.sessionIdentity
import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.api.BackendWarmingException
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.OrderHistoryItem
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant

class OrderHistoryRepository @Inject constructor(
    private val sessionStorage: SessionStorage,
    private val apiService: ApiService
) {
    internal val sessionRevision = sessionStorage.sessionRevision

    internal fun sessionIdentity(): SessionIdentity = sessionStorage.sessionIdentity()

    // A null result belongs to a superseded session and must not reach the screen.
    internal suspend fun getOrderHistory(
        session: SessionIdentity = sessionIdentity()
    ): NetworkResult<List<OrderHistoryItem>>? {
        if (sessionIdentity() != session) return null
        val token = session.token
        if (token.isNullOrBlank()) return NetworkResult.Error(DataError.Unauthorized)

        val result = try {
            val response = apiService.getOrderHistory("Bearer $token")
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
        currentCoroutineContext().ensureActive()
        return result.takeIf { sessionIdentity() == session }
    }
}
