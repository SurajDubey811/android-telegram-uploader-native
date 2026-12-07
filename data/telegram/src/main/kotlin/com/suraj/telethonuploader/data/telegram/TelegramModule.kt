package com.suraj.telethonuploader.data.telegram

import com.suraj.telethonuploader.domain.upload.TelegramGateway
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class TelegramModule {
    @Binds
    @Singleton
    abstract fun bindTdClientTransport(impl: AndroidTdClientTransport): TdClientTransport

    @Binds
    @Singleton
    abstract fun bindTelegramGateway(impl: TdLibTelegramGateway): TelegramGateway
}
