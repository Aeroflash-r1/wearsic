package com.wearsic.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PlayEventDao {

    @Insert
    suspend fun insert(event: PlayEventEntity)

    /** Most recent plays first — the stats screen derives everything from this window. */
    @Query("SELECT * FROM play_events ORDER BY playedAt DESC LIMIT 5000")
    fun observeRecent(): Flow<List<PlayEventEntity>>

    @Query("SELECT COUNT(*) FROM play_events")
    suspend fun countAll(): Long

    @Query("DELETE FROM play_events WHERE playedAt < :cutoffMillis")
    suspend fun pruneOlderThan(cutoffMillis: Long)
}
