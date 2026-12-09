package com.wearsic.app.network

import com.wearsic.app.network.model.AlbumSearchResponseDto
import com.wearsic.app.network.model.PlaylistWithTracksDto
import com.wearsic.app.network.model.SearchResultsResponseDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Guards the Protobuf mirror contract: bytes laid out exactly like the
 * SERVER's DTOs (Models.kt field numbers, server field names) must decode
 * into this app's differently-named mirror DTOs. Server-only fields the
 * watch does not model (uploadAgeText=7, trackCount=5, uploaderVerified=6)
 * must be skipped, and nullables must stay null — a renumbering on either
 * side fails here instead of silently garbling titles/artists on the wrist.
 */
@OptIn(ExperimentalSerializationApi::class)
class ProtoTrackDtoTest {

    // ---- Server-shaped mirrors (field numbers copied from Models.kt) ----

    @Serializable
    private data class ServerTrack(
        @ProtoNumber(1) val videoId: String,
        @ProtoNumber(2) val title: String,
        @ProtoNumber(3) val uploader: String,
        @ProtoNumber(4) val durationMs: Long = 0L,
        @ProtoNumber(5) val thumbnailUrl: String? = null,
        @ProtoNumber(6) val albumName: String? = null,
        @ProtoNumber(7) val uploadAgeText: String? = null,
    )

    @Serializable
    private data class ServerSearch(@ProtoNumber(1) val results: List<ServerTrack>)

    @Serializable
    private data class ServerAlbum(
        @ProtoNumber(1) val id: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val uploader: String,
        @ProtoNumber(4) val thumbnailUrl: String? = null,
        @ProtoNumber(5) val trackCount: Long = 0,
        @ProtoNumber(6) val uploaderVerified: Boolean = false,
    )

    @Serializable
    private data class ServerAlbumSearch(@ProtoNumber(1) val results: List<ServerAlbum>)

    @Serializable
    private data class ServerPlaylist(
        @ProtoNumber(1) val id: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val tracks: List<ServerTrack>,
    )

    private val serverTracks = listOf(
        ServerTrack(
            videoId = "dQw4w9WgXcQ",
            title = "Never Gonna Give You Up",
            uploader = "Rick Astley",
            durationMs = 213_000L,
            thumbnailUrl = null,
            albumName = "Whenever You Need Somebody",
            uploadAgeText = "17y ago",
        ),
        ServerTrack(
            videoId = "abc12345678",
            title = "Second Song",
            uploader = "Some Artist",
            durationMs = 0L,
            thumbnailUrl = "https://example.invalid/thumb.jpg",
            albumName = null,
            uploadAgeText = null,
        ),
    )

    @Test
    fun decodesServerSearchBytesIntoWatchDtos() {
        val bytes = ProtoBuf.encodeToByteArray(
            ServerSearch.serializer(), ServerSearch(serverTracks),
        )
        val dto = ProtoBuf.decodeFromByteArray(SearchResultsResponseDto.serializer(), bytes)

        assertEquals(2, dto.results.size)
        val first = dto.results[0]
        assertEquals("dQw4w9WgXcQ", first.id)
        assertEquals("Never Gonna Give You Up", first.title)
        assertEquals("Rick Astley", first.artist)
        assertEquals(213_000L, first.durationMs)
        assertNull(first.artworkUrl)
        assertEquals("Whenever You Need Somebody", first.albumName)
        // The server never sends the legacy `album` alias; field 7
        // (uploadAgeText) is unknown to this DTO and must be skipped.
        assertNull(first.album)
        assertEquals("", first.streamUrl)

        val second = dto.results[1]
        assertEquals("https://example.invalid/thumb.jpg", second.artworkUrl)
        assertNull(second.albumName)
        assertEquals(0L, second.durationMs)
    }

    @Test
    fun decodesServerAlbumSearchBytes() {
        val serverAlbums = listOf(
            ServerAlbum(
                id = "https://music.youtube.com/playlist?list=OLAK123",
                name = "Blue Lines",
                uploader = "Massive Attack",
                thumbnailUrl = null,
                trackCount = 9L,
                uploaderVerified = true,
            ),
        )
        val bytes = ProtoBuf.encodeToByteArray(
            ServerAlbumSearch.serializer(), ServerAlbumSearch(serverAlbums),
        )
        val dto = ProtoBuf.decodeFromByteArray(AlbumSearchResponseDto.serializer(), bytes)
        assertEquals(1, dto.results.size)
        assertEquals("Blue Lines", dto.results[0].name)
        assertEquals("Massive Attack", dto.results[0].uploader)
        assertNull(dto.results[0].thumbnailUrl)
    }

    @Test
    fun decodesServerPlaylistBytes() {
        val bytes = ProtoBuf.encodeToByteArray(
            ServerPlaylist.serializer(),
            ServerPlaylist(id = "pl1", name = "Favs", tracks = serverTracks),
        )
        val dto = ProtoBuf.decodeFromByteArray(PlaylistWithTracksDto.serializer(), bytes)
        assertEquals("pl1", dto.id)
        assertEquals("Favs", dto.name)
        assertEquals(2, dto.tracks.size)
        assertEquals("abc12345678", dto.tracks[1].id)
    }
}
