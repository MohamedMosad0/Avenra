package com.avenra.app.data.repository

import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.ifCurrentSession
import com.avenra.app.data.local.session.sessionIdentity
import com.avenra.app.data.remote.api.ApiService
import com.avenra.app.data.remote.api.BackendWarmingException
import com.avenra.app.data.remote.dto.AuthResponseDto
import com.avenra.app.data.remote.dto.SignInRequestDto
import com.avenra.app.data.remote.dto.SignUpRequestDto
import com.avenra.app.domain.model.DataError
import com.avenra.app.domain.model.NetworkResult
import com.avenra.app.domain.model.UserProfile
import com.google.gson.Gson
import com.google.gson.JsonObject
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import retrofit2.HttpException
import java.io.IOException

class AuthRepository @Inject constructor(
    private val apiService: ApiService,
    private val sessionStorage: SessionStorage,
    private val gson: Gson
) {
    val currentUser: StateFlow<UserProfile?> = sessionStorage.currentUser
    val isLoggedIn: StateFlow<Boolean> = sessionStorage.isLoggedIn

    fun signUp(
        fullName: String,
        email: String,
        password: String,
        mobileNumber: String?,
        address: String?
    ): Flow<NetworkResult<UserProfile>> = authenticate {
        apiService.signUp(
            SignUpRequestDto(
                fullName = fullName.trim(),
                email = email.trim(),
                password = password,
                mobileNumber = mobileNumber?.trim(),
                address = address?.trim()
            )
        )
    }

    fun signIn(email: String, password: String): Flow<NetworkResult<UserProfile>> = authenticate {
        apiService.signIn(SignInRequestDto(email = email.trim(), password = password))
    }

    private fun authenticate(request: suspend () -> AuthResponseDto): Flow<NetworkResult<UserProfile>> = flow {
        val session = sessionStorage.sessionIdentity()
        val result = try {
            val response = request()
            currentCoroutineContext().ensureActive()
            val profile = response.user.toUserProfile(isLoggedIn = true)
            if (!sessionStorage.ifCurrentSession(session) { sessionStorage.saveSession(profile, response.token) }) {
                return@flow
            }
            NetworkResult.Success(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (sessionStorage.sessionIdentity() != session) return@flow
            authError(e)
        }
        emit(result)
    }

    fun fetchCurrentProfile(): Flow<NetworkResult<UserProfile>> = flow {
        val session = sessionStorage.sessionIdentity()
        val token = session.token
        if (token.isNullOrBlank()) {
            emit(NetworkResult.Error(DataError.Unauthorized))
            return@flow
        }

        val result = try {
            val response = apiService.getProfile("Bearer $token")
            currentCoroutineContext().ensureActive()
            val profile = response.user.toUserProfile(isLoggedIn = true)
            if (!sessionStorage.ifCurrentSession(session) { sessionStorage.saveSession(profile, token) }) {
                return@flow
            }
            NetworkResult.Success(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(sessionStorage) {
                if (sessionStorage.sessionIdentity() != session) return@flow
                if (e is HttpException && e.code() == 401) {
                    sessionStorage.clearSession()
                }
                val cached = if (e is IOException && e !is BackendWarmingException) {
                    sessionStorage.getUserProfile()
                } else null
                if (cached == null) authError(e) else NetworkResult.Success(cached)
            }
        }
        emit(result)
    }

    suspend fun signOut() {
        val session = sessionStorage.sessionIdentity()
        try {
            if (!session.token.isNullOrBlank()) {
                apiService.revokeSession("Bearer ${session.token}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The original session is cleared locally even if remote revocation fails.
        } finally {
            sessionStorage.ifCurrentSession(session, sessionStorage::clearSession)
        }
    }

    private fun authError(exception: Exception): NetworkResult.Error {
        val error = when (exception) {
            is HttpException -> parseHttpError(exception)
            is BackendWarmingException -> DataError.Warming
            is IOException -> DataError.Network
            else -> DataError.Unknown(exception.message)
        }
        return NetworkResult.Error(error, exception)
    }

    private fun parseHttpError(exception: HttpException): DataError.Server {
        return try {
            val errorBody = exception.response()?.errorBody()?.string()
            if (!errorBody.isNullOrBlank()) {
                val json = gson.fromJson(errorBody, JsonObject::class.java)
                val code = json.get("code")?.asString
                val message = json.get("message")?.asString
                DataError.Server(statusCode = exception.code(), errorCode = code, message = message)
            } else {
                DataError.Server(statusCode = exception.code())
            }
        } catch (_: Exception) {
            DataError.Server(statusCode = exception.code())
        }
    }
}
