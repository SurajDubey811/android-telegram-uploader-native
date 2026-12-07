package com.suraj.telethonuploader.core.storage

import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.common.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class StorageBindsModule {
    @Binds
    @Singleton
    abstract fun bindCredentialStore(impl: EncryptedCredentialStore): CredentialStore

    @Binds
    @Singleton
    abstract fun bindClock(impl: SystemClock): Clock
}

@Module
@InstallIn(SingletonComponent::class)
object CommonProvidesModule {
    @Provides
    @Singleton
    fun provideAppDispatchers(): AppDispatchers = AppDispatchers()

    @Provides
    @Singleton
    fun provideRedactingLogger(
        clock: Clock,
        fileSink: FileDiagnosticLogSink,
    ): RedactingLogger {
        return RedactingLogger(clock, listOf(fileSink))
    }
}
