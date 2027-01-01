package com.avenra.app.data.local.session

import com.avenra.app.domain.model.UserProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val unchangedSessionRevision = MutableStateFlow(0L).asStateFlow()

interface SessionStorage {
    val currentUser: StateFlow<UserProfile?>
    val isLoggedIn: StateFlow<Boolean>
    // Update on principal or token changes, including sign-out and re-entry with the same token.
    val sessionRevision: StateFlow<Long> get() = unchangedSessionRevision
    fun saveSession(user: UserProfile, token: String)
    fun clearSession()
    fun getToken(): String?
    fun getUserProfile(): UserProfile?
}

internal data class SessionIdentity(val userId: String?, val token: String?, val revision: Long) {
    override fun toString() = "SessionIdentity(revision=$revision)"
}

// Session writes and the guarded session operation use the same monitor.
internal fun SessionStorage.sessionIdentity(): SessionIdentity = synchronized(this) {
    SessionIdentity(getUserProfile()?.id, getToken(), sessionRevision.value)
}

internal inline fun SessionStorage.ifCurrentSession(session: SessionIdentity, action: () -> Unit): Boolean {
    return synchronized(this) {
        if (sessionIdentity() != session) return@synchronized false
        action()
        true
    }
}
