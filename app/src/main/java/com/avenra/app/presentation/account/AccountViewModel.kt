package com.avenra.app.presentation.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.repository.AuthRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

@HiltViewModel
class AccountViewModel @Inject constructor(
    private val sessionStorage: SessionStorage,
    private val authRepository: AuthRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow<AccountUiState>(AccountUiState.Loading)
    val uiState: StateFlow<AccountUiState> = _uiState.asStateFlow()

    init {
        loadUserProfile()
    }

    fun loadUserProfile() {
        viewModelScope.launch {
            sessionStorage.currentUser
                .catch { error ->
                    _uiState.value = AccountUiState.Error(error.message ?: "Failed to load profile")
                }
                .collect { profile ->
                    if (profile != null && profile.isLoggedIn) {
                        _uiState.value = AccountUiState.Success(profile)
                    } else {
                        _uiState.value = AccountUiState.Unauthenticated
                    }
                }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            authRepository.signOut()
            _uiState.value = AccountUiState.Unauthenticated
        }
    }
}
