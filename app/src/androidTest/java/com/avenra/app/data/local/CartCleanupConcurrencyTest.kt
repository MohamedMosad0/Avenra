package com.avenra.app.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.avenra.app.data.local.db.AppDatabase
import com.avenra.app.data.local.entity.CartEntity
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.ifCurrentSession
import com.avenra.app.data.local.session.sessionIdentity
import com.avenra.app.domain.model.UserProfile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CartCleanupConcurrencyTest {
    @Test
    fun writerQueuedDuringCheckoutCleanupSurvivesTheDelete() = runBlocking {
        raceCleanupWithWriter(switchSession = false)
    }

    @Test
    fun sessionSwitchAfterSnapshotReadSkipsTheDelete() = runBlocking {
        raceCleanupWithWriter(switchSession = true)
    }

    private suspend fun raceCleanupWithWriter(switchSession: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            withTimeout(10_000) {
                coroutineScope {
                    val cart = database.cartDao()
                    val original = CartEntity("original", "original", "Original", "", 100.0, null, 1, "", "", 1L)
                    val added = original.copy(id = "added", productId = "added", addedAt = 2L)
                    cart.upsertCartItem(original)
                    val snapshot = cart.readCheckoutCart()
                    val sessions = MutableTestSession()
                    val originalSession = sessions.sessionIdentity()

                    val snapshotRead = CompletableDeferred<Unit>()
                    val releaseDelete = CountDownLatch(1)
                    val cleanup = async {
                        cart.clearCheckoutCart(snapshot) { delete ->
                            assertTrue("The snapshot callback must run within a real Room transaction", database.inTransaction())
                            snapshotRead.complete(Unit)
                            check(releaseDelete.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release DELETE" }
                            sessions.ifCurrentSession(originalSession, delete)
                        }
                    }
                    val writer = try {
                        snapshotRead.await()
                        if (switchSession) sessions.saveSession(UserProfile("next", "Next", ""), "next-token")
                        async(start = CoroutineStart.UNDISPATCHED) { cart.upsertCartItem(added) }.also {
                            assertFalse("A writer cannot finish while the cleanup transaction is paused", it.isCompleted)
                        }
                    } finally {
                        releaseDelete.countDown()
                    }
                    cleanup.await()
                    writer.await()

                    val expected = if (switchSession) listOf(added, original) else listOf(added)
                    assertEquals(expected, cart.readCheckoutCart())
                }
            }
        } finally {
            database.close()
        }
    }

    private class MutableTestSession : SessionStorage {
        override val currentUser = MutableStateFlow<UserProfile?>(UserProfile("original", "Original", ""))
        override val isLoggedIn = MutableStateFlow(true)
        override val sessionRevision = MutableStateFlow(0L)
        private var token: String? = "original-token"

        @Synchronized
        override fun saveSession(user: UserProfile, token: String) {
            this.token = token
            currentUser.value = user
            isLoggedIn.value = true
            sessionRevision.value++
        }

        override fun clearSession() = error("Unexpected sign-out")
        override fun getToken(): String? = token
        override fun getUserProfile(): UserProfile? = currentUser.value
    }
}
