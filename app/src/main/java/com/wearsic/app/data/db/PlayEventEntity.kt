package com.wearsic.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per play start (inserted from the recents recorder). Powers the
 * Statistics screen: weekly digest, top artists, listening history.
 * Pruned to ~400 days by the recent repository so the table stays small.
 */
@Entity(
    tableName = "play_events",
    indices = [Index(value = ["playedAt"])],
)
data class PlayEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val trackId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val playedAt: Long,
    /** Artwork URL at play time (v10+; older rows carry ""). */
    val artworkUrl: String = "",
)
