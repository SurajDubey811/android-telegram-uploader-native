package com.suraj.telethonuploader.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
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
    version = 2,
    exportSchema = true,
)
@TypeConverters(UploadStatusConverters::class)
abstract class UploadDatabase : RoomDatabase() {
    abstract fun uploadDao(): UploadDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_items ADD COLUMN is_skipped INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_items ADD COLUMN priority_order INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_roots ADD COLUMN target_channel_id INTEGER")
                db.execSQL("ALTER TABLE scan_roots ADD COLUMN target_channel_label TEXT")
            }
        }
    }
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
            .addMigrations(UploadDatabase.MIGRATION_1_2)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .fallbackToDestructiveMigrationOnDowngrade(false)
            .build()
    }

    @Provides
    fun provideUploadDao(database: UploadDatabase): UploadDao = database.uploadDao()
}
