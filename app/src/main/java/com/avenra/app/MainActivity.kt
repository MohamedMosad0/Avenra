package com.avenra.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import com.avenra.app.data.repository.AuthRepository
import com.avenra.app.navigation.RootNavHost
import com.avenra.app.ui.theme.Theme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var authRepository: AuthRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LaunchedEffect(Unit) {
                // The repository updates or clears the saved session after validation.
                authRepository.fetchCurrentProfile().collect {}
            }
            Theme {
                RootNavHost()
            }
        }
    }
}
