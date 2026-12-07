package com.suraj.telethonuploader.data.media

import com.suraj.telethonuploader.domain.upload.MediaStageGateway
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class MediaModule {
    @Binds
    @Singleton
    abstract fun bindSafTreeReader(impl: AndroidSafTreeReader): SafTreeReader

    @Binds
    @Singleton
    abstract fun bindMediaStageGateway(impl: StagingStorageManager): MediaStageGateway
}
