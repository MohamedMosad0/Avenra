package com.avenra.app.di

import android.content.Context
import com.avenra.app.data.local.session.SessionStorage
import com.avenra.app.data.local.session.UserSessionStorage
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SessionModule {
    @Provides
    @Singleton
    fun provideSessionStorage(@ApplicationContext context: Context): SessionStorage =
        UserSessionStorage(UserSessionStorage.createEncryptedPrefs(context))
}
