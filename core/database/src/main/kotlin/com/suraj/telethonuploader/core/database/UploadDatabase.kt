package com.suraj.telethonuploader.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

@Database(
    entities = [
        UploadItemEntity::class,
        UploadActivityEntity::class,
        ScanRootEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(UploadStatusConverters::class)
abstract class UploadDatabase : RoomDatabase() {
    abstract fun uploadDao(): UploadDao
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideUploadDatabase(@ApplicationContext context: Context): UploadDatabase {
        val dbDir = File(context.noBackupFilesDir, "db").apply { mkdirs() }
        val dbFile = File(dbDir, "native_uploader.db")
        return Room.databaseBuilder(
            context,
            UploadDatabase::class.java,
            dbFile.absolutePath,
        )
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .fallbackToDestructiveMigrationOnDowngrade(false)
            .build()
    }

    @Provides
    fun provideUploadDao(database: UploadDatabase): UploadDao = database.uploadDao()
}
