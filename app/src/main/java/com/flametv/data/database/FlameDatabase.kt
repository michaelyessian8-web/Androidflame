package com.flametv.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [MediaItemEntity::class], version = 1, exportSchema = false)
abstract class FlameDatabase : RoomDatabase() {
    abstract fun mediaItemDao(): MediaItemDao

    companion object {
        @Volatile private var INSTANCE: FlameDatabase? = null

        fun get(context: Context): FlameDatabase = INSTANCE ?: synchronized(this) {
            Room.databaseBuilder(
                context.applicationContext,
                FlameDatabase::class.java,
                "flametv.db"
            ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
        }
    }
}
