package com.wearsic.app.ui.navigation

import android.net.Uri

sealed class Screen(val route: String) {
    /** The four-tab app shell (Home/Library/Search/Mix) — start destination. */
    data object Hub : Screen("hub")
    data object Library : Screen("library")
    data object Search : Screen("search")
    data object Player : Screen("player")
    data object Volume : Screen("volume")
    data object Equalizer : Screen("equalizer")
    data object Stats : Screen("stats")
    data object Settings : Screen("settings")
    data object Downloads : Screen("downloads")
    data object Queue : Screen("queue")
    data object Playlists : Screen("playlists")
    data object Albums : Screen("albums")
    data object Storage : Screen("storage")
    data object ServerDashboard : Screen("server-dashboard")
    data object Favorites : Screen("favorites")
    data object PlaylistDetail : Screen("playlist/{id}/{name}") {
        fun createRoute(id: String, name: String): String =
            "playlist/${Uri.encode(id)}/${Uri.encode(name)}"
    }
    data object Artists : Screen("artists")
    data object ArtistDetail : Screen("artist/{id}/{name}") {
        fun createRoute(id: String, name: String): String =
            "artist/${Uri.encode(id)}/${Uri.encode(name)}"
    }
    data object MadeForYou : Screen("made-for-you")
    data object Account : Screen("account")
}
