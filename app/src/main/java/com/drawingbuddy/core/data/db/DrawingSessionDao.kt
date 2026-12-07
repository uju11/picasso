package com.drawingbuddy.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DrawingSessionDao {

    @Query("SELECT * FROM drawing_sessions ORDER BY updatedAtMs DESC")
    fun observeSessions(): Flow<List<DrawingSessionEntity>>

    @Query("SELECT * FROM drawing_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getById(sessionId: Long): DrawingSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: DrawingSessionEntity): Long

    @Query("DELETE FROM drawing_sessions WHERE id = :sessionId")
    suspend fun deleteById(sessionId: Long)
}
