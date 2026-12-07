package com.drawingbuddy.core.data.db

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDrawingBuddyDatabase(
        @ApplicationContext context: Context,
    ): DrawingBuddyDatabase = Room.databaseBuilder(
        context.applicationContext,
        DrawingBuddyDatabase::class.java,
        "drawing_buddy.db",
    ).build()

    @Provides
    fun provideDrawingSessionDao(
        database: DrawingBuddyDatabase,
    ): DrawingSessionDao = database.drawingSessionDao()
}
