package com.wearsic.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        WearsicDownloadEntity::class,
        WearsicRecentTrackEntity::class,
        WearsicFavoriteTrackEntity::class,
        WearsicLyricsEntity::class,
        PlayEventEntity::class,
    ],
    version = 11,
    exportSchema = true,
)
abstract class WearsicDatabase : RoomDatabase() {

    abstract fun downloadDao(): DownloadDao

    abstract fun recentTrackDao(): RecentTrackDao

    abstract fun favoriteDao(): FavoriteDao

    abstract fun lyricsDao(): LyricsDao

    abstract fun playEventDao(): PlayEventDao

    companion object {
        @Volatile
        private var INSTANCE: WearsicDatabase? = null

        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS recent_tracks (" +
                        "trackId TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, " +
                        "artist TEXT NOT NULL, " +
                        "album TEXT, " +
                        "artworkUrl TEXT, " +
                        "durationMs INTEGER NOT NULL, " +
                        "mediaUri TEXT NOT NULL, " +
                        "playedAt INTEGER NOT NULL)"
                )
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN autoCached INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Persisted deferred-deletion intent for COMPLETED AUTO rows
                // whose file was in use when deletion was requested.
                db.execSQL("ALTER TABLE downloads ADD COLUMN pendingDeletion INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Local-first favorites (1.9.39): favorites live on the watch. The
        // table is created empty; existing server favorites are merged in the
        // first time the app connects (see WearsicFavoriteRepository).
        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS favorite_tracks (" +
                        "trackId TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, " +
                        "artist TEXT NOT NULL, " +
                        "album TEXT, " +
                        "artworkUrl TEXT, " +
                        "durationMs INTEGER NOT NULL, " +
                        "mediaUri TEXT NOT NULL, " +
                        "addedAt INTEGER NOT NULL)"
                )
            }
        }

        // Offline lyrics cache (1.9.45): one row per saved song, lines as JSON.
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS lyrics_cache (" +
                        "trackId TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, " +
                        "artist TEXT NOT NULL, " +
                        "mode TEXT NOT NULL, " +
                        "source TEXT, " +
                        "linesJson TEXT NOT NULL, " +
                        "durationMs INTEGER NOT NULL, " +
                        "fetchedAt INTEGER NOT NULL)"
                )
            }
        }

        // Play counts (1.9.49 redesign): cumulative listens per recent row —
        // powers the "Most played" shelf. Existing rows start at 1.
        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recent_tracks ADD COLUMN playCount INTEGER NOT NULL DEFAULT 1")
            }
        }

        // Artist channel ids (UC…): saved rows remember which channel their
        // artist links to so "open artist" can skip the server's
        // name-resolution search. Existing rows simply have none (null).
        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recent_tracks ADD COLUMN artistChannelId TEXT")
                db.execSQL("ALTER TABLE favorite_tracks ADD COLUMN artistChannelId TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN artistChannelId TEXT")
            }
        }

        // Play history for the Statistics screen (weekly digest, top
        // artists). Starts empty; history accumulates from here.
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS play_events (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "trackId TEXT NOT NULL, " +
                        "title TEXT NOT NULL, " +
                        "artist TEXT NOT NULL, " +
                        "durationMs INTEGER NOT NULL, " +
                        "playedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_play_events_playedAt ON play_events(playedAt)"
                )
            }
        }

        // v10: play_events.artworkUrl so Statistics can show the actual
        // song photo on the most-played card. Older rows default to "".
        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE play_events ADD COLUMN artworkUrl TEXT NOT NULL DEFAULT ''")
            }
        }

        // v11: pendingDeletionUser records WHY a deferred deletion was asked
        // for (user delete/clear vs AUTO-eviction cleanup). Existing flags
        // came from user-visible deletes or eviction of AUTO rows only, and
        // default 0 is read as "auto intent" (never deletes a MANUAL row).
        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN pendingDeletionUser INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun getInstance(context: Context): WearsicDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    WearsicDatabase::class.java,
                    "wearsic_database.db"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                    )
                    // Downgrade-only destructive fallback: installing an older
                    // build over a newer DB rebuilds empty instead of crashing.
                    // An UPGRADE without a migration deliberately fails loud
                    // (developer-visible crash in testing) rather than silently
                    // wiping favorites/recents/download metadata on a watch.
                    .fallbackToDestructiveMigrationOnDowngrade(true)
                    .build().also { INSTANCE = it }
            }
        }
    }
}