package com.flametv.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [MediaItemEntity::class], version = 2, exportSchema = false)
abstract class FlameDatabase : RoomDatabase() {
    abstract fun mediaItemDao(): MediaItemDao

    companion object {
        @Volatile private var INSTANCE: FlameDatabase? = null

        /** v1 -> v2: incomplete-download columns (library shows streamable
         *  in-progress titles). Preserves all existing rows/progress. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_items ADD COLUMN incomplete INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_items ADD COLUMN streamHash TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE media_items ADD COLUMN downloadPercent REAL NOT NULL DEFAULT 0")
            }
        }

        fun get(context: Context): FlameDatabase = INSTANCE ?: synchronized(this) {
            Room.databaseBuilder(
                context.applicationContext,
                FlameDatabase::class.java,
                "flametv.db"
            ).addMigrations(MIGRATION_1_2).fallbackToDestructiveMigration().build().also { INSTANCE = it }
        }
    }
}
