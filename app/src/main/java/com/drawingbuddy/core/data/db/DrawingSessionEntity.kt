package com.drawingbuddy.core.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "drawing_sessions")
data class DrawingSessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val name: String,
    val mode: String,
    val referenceImageUri: String?,
    val referenceLocalPath: String?,
    val calibrationJson: String,
    val surfaceJson: String,
    val gridJson: String,
    val overlayJson: String,
    val thumbnailPath: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)
