package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        MessageRecordEntity::class,
        SegmentOutcomeEntity::class,
        MessageTimelineEventEntity::class,
        PendingRemoteEventEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao
    abstract fun segmentOutcomeDao(): SegmentOutcomeDao
    abstract fun messageTimelineDao(): MessageTimelineDao
    abstract fun pendingRemoteEventDao(): PendingRemoteEventDao

    companion object {
        const val DATABASE_NAME = "tukri_sms_gateway.db"

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DATABASE_NAME
            ).build()
    }
}
