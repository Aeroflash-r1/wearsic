package com.wearsic.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end migration-chain proof: a database file created with the v1
 * schema (the `downloads` table as it existed before the tracked
 * migrations accumulated columns) must upgrade through 1→2→…→10 with its
 * rows intact, and Room's final schema validation must pass (no
 * destructive fallback is registered, so a schema mismatch would throw).
 *
 * Exported schema JSONs exist only for v4+ (schemas 1–3 predate
 * exportSchema), which is why this drives the real Migration objects
 * instead of MigrationTestHelper: the chain itself is the contract a
 * years-old install actually depends on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dbFile: File

    @After
    fun tearDown() {
        if (::dbFile.isInitialized) {
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                File(dbFile.absolutePath + suffix).delete()
            }
        }
    }

    /** The v1 `downloads` shape: today's entity minus autoCached (v3) and pendingDeletion (v4). */
    private fun createV1Database(): File {
        val file = File(context.cacheDir, "migration-v1-${System.nanoTime()}.db")
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file.absolutePath, null).use { db ->
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS downloads (" +
                    "trackId TEXT NOT NULL PRIMARY KEY, " +
                    "title TEXT NOT NULL, " +
                    "artist TEXT NOT NULL, " +
                    "album TEXT, " +
                    "artworkUrl TEXT, " +
                    "durationMs INTEGER NOT NULL, " +
                    "localFilePath TEXT NOT NULL, " +
                    "originalStreamUrl TEXT NOT NULL, " +
                    "downloadState TEXT NOT NULL, " +
                    "progress INTEGER NOT NULL, " +
                    "fileSizeBytes INTEGER NOT NULL, " +
                    "errorMessage TEXT, " +
                    "createdAt INTEGER NOT NULL)"
            )
            db.execSQL(
                "INSERT INTO downloads VALUES (" +
                    "'vid12345678', 'Legacy Song', 'Legacy Artist', 'Legacy Album', NULL, " +
                    "180000, '/data/local.mp3', 'https://example.invalid/stream', 'COMPLETED', " +
                    "100, 123456, NULL, 1700000000000)"
            )
            db.version = 1
        }
        return file
    }

    private fun openMigrated(file: File): WearsicDatabase =
        Room.databaseBuilder(context, WearsicDatabase::class.java, file.absolutePath)
            .addMigrations(
                WearsicDatabase.MIGRATION_1_2,
                WearsicDatabase.MIGRATION_2_3,
                WearsicDatabase.MIGRATION_3_4,
                WearsicDatabase.MIGRATION_4_5,
                WearsicDatabase.MIGRATION_5_6,
                WearsicDatabase.MIGRATION_6_7,
                WearsicDatabase.MIGRATION_7_8,
                WearsicDatabase.MIGRATION_8_9,
                WearsicDatabase.MIGRATION_9_10,
                WearsicDatabase.MIGRATION_10_11,
            )
            .allowMainThreadQueries()
            .build()

    @Test
    fun `v1 database migrates to v11 with the download row intact`() = runBlocking {
        dbFile = createV1Database()
        val db = openMigrated(dbFile)

        // Opening the helper runs the whole chain and validates the final
        // schema against the current entities (Room throws otherwise).
        val row = db.downloadDao().getDownloadById("vid12345678")
        assertNotNull("the pre-migration download row must survive", row)
        assertEquals("Legacy Song", row!!.title)
        assertEquals("COMPLETED", row.downloadState)
        assertFalse("autoCached added by MIGRATION_2_3 must default to false", row.autoCached)
        assertFalse("pendingDeletion added by MIGRATION_3_4 must default to false", row.pendingDeletion)
        assertFalse("pendingDeletionUser added by MIGRATION_10_11 must default to false", row.pendingDeletionUser)

        db.openHelper.readableDatabase.use { sqlite ->
            var version = -1
            sqlite.query("PRAGMA user_version").use { cursor ->
                if (cursor.moveToFirst()) version = cursor.getInt(0)
            }
            assertEquals(11, version)

            val tables = mutableSetOf<String>()
            sqlite.query(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            ).use { cursor ->
                while (cursor.moveToNext()) tables.add(cursor.getString(0))
            }
            assertTrue("recent_tracks (v2) must exist", "recent_tracks" in tables)
            assertTrue("favorite_tracks (v5) must exist", "favorite_tracks" in tables)
            assertTrue("lyrics_cache (v6) must exist", "lyrics_cache" in tables)

            val playEventCols = mutableSetOf<String>()
            sqlite.query("PRAGMA table_info(play_events)").use { cursor ->
                while (cursor.moveToNext()) playEventCols.add(cursor.getString(1))
            }
            assertTrue("play_events.artworkUrl (v10) must exist", "artworkUrl" in playEventCols)
        }
        db.close()
        Unit
    }

    @Test
    fun `a fresh v10 database still creates cleanly`() = runBlocking {
        dbFile = File(context.cacheDir, "migration-fresh-${System.nanoTime()}.db")
        dbFile.delete()
        val db = openMigrated(dbFile)
        assertTrue(db.downloadDao().getAllDownloads().isEmpty())
        db.close()
        Unit
    }
}
