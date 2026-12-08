package com.wearsic.app.data

import com.wearsic.app.model.Track
import java.util.Locale

/**
 * Queue extension after a picked track: related music with the seed removed
 * and no repeated song.
 *
 * Dedup is by normalized TITLE, not only by video id: the same song uploaded
 * by another channel/artist has a different id but the same title, and that
 * is exactly the repetition the queue used to show ("same song from different
 * artist"). Bracketed variants and "- Slowed"/"- Sped up" suffixes normalize
 * to the same key, so a slowed re-upload cannot follow the original either.
 */
internal fun relatedQueueFor(seed: Track, related: List<Track>, limit: Int = 15): List<Track> {
    if (limit <= 0) return emptyList()
    val seenIds = hashSetOf(seed.id)
    val seenTitles = hashSetOf(normalizeSongTitle(seed.title))
    val out = ArrayList<Track>(limit)
    for (track in related) {
        if (track.id.isBlank() || !seenIds.add(track.id)) continue
        if (!seenTitles.add(normalizeSongTitle(track.title))) continue
        out.add(track)
        if (out.size == limit) break
    }
    return out
}

/** Lowercase, variant-free title used only for queue deduplication. */
internal fun normalizeSongTitle(title: String): String =
    title.lowercase(Locale.ROOT)
        // (Slowed + Reverb), [8D], {Remix}, …
        .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]|\\{[^}]*\\}"), " ")
        .substringBefore(" feat.")
        .substringBefore(" ft.")
        // trailing "- Slowed", "– Sped up version", …
        .replace(Regex("\\s[-–]\\s*(slowed|sped up|speed up|reverb|8d|remix|instrumental|cover|live|version).*$"), " ")
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
