package com.avenra.app.di

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.avenra.app.data.local.dao.CartDao
import com.avenra.app.data.local.dao.WishlistDao
import com.avenra.app.data.local.db.AppDatabase
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.remote.api.BackendWarmupMonitor
import com.avenra.app.data.repository.AuthRepository
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import javax.inject.Provider
import okhttp3.OkHttpClient
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Retrofit

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class HiltDependencyGraphTest {
    @get:Rule val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var sessions: Provider<SessionStorage>
    @Inject lateinit var databases: Provider<AppDatabase>
    @Inject lateinit var cartDaos: Provider<CartDao>
    @Inject lateinit var wishlistDaos: Provider<WishlistDao>
    @Inject lateinit var retrofits: Provider<Retrofit>
    @Inject lateinit var clients: Provider<OkHttpClient>
    @Inject lateinit var warmupMonitors: Provider<BackendWarmupMonitor>
    @Inject lateinit var authRepository: AuthRepository

    @Test
    fun productionBindingsShareStorageDatabaseAndNetworkInstances() {
        hiltRule.inject()

        val session = sessions.assertSingleton()
        assertSame(session.currentUser, authRepository.currentUser)
        assertSame(session.isLoggedIn, authRepository.isLoggedIn)

        val database = databases.assertSingleton()
        assertSame(database.cartDao(), cartDaos.assertSingleton())
        assertSame(database.wishlistDao(), wishlistDaos.assertSingleton())

        val retrofit = retrofits.assertSingleton()
        assertSame(clients.assertSingleton(), retrofit.callFactory())
        warmupMonitors.assertSingleton()
    }

    private fun <T : Any> Provider<T>.assertSingleton(): T {
        val instance = get()
        assertSame(instance, get())
        return instance
    }
}
