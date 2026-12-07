package com.drawingbuddy.core.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [DrawingSessionEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class DrawingBuddyDatabase : RoomDatabase() {
    abstract fun drawingSessionDao(): DrawingSessionDao
}
