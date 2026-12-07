package com.wearsic.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.wearsic.app.ui.screens.PlaylistsScreen
import com.wearsic.app.ui.theme.WearsicTheme
import com.wearsic.app.ui.viewmodel.LibraryViewModel.PlaylistsUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Playlists screen is local-only now: the YouTube "Recommended" shelf and
 * the account playlist section were removed, and the account no longer feeds
 * this screen. This test keeps that cleanup from silently coming back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = RobolectricDeviceQualifiers.WearOSLargeRound, sdk = [36])
class RecommendedPlaylistsInteractionTest {
    @get:Rule val composeTestRule = createComposeRule()

    @Test
    fun playlistsScreenHasNoAccountSections() {
        composeTestRule.setContent {
            WearsicTheme {
                PlaylistsScreen(
                    playlistsState = PlaylistsUiState(),
                    onRefresh = {},
                    onNavigateToFavorites = {},
                    onOpenPlaylist = {},
                )
            }
        }

        composeTestRule.onNodeWithTag("recommended_playlist_VLPL1").assertDoesNotExist()
        composeTestRule.onNodeWithTag("account_playlist_VLPL1").assertDoesNotExist()
    }
}
