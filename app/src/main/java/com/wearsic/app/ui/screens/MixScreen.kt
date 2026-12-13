package com.wearsic.app.ui.screens
import com.wearsic.app.ui.theme.wearsicHeroCardBrush
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.FlagshipColors
import com.wearsic.app.ui.theme.FlagshipBodyFont
import com.wearsic.app.ui.theme.FlagshipDisplayFont

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wearsic.app.model.AccountMix
import com.wearsic.app.model.Track
import com.wearsic.app.ui.components.WearsicAlbumTile
import com.wearsic.app.ui.components.WearsicSearchShimmerRow
import com.wearsic.app.ui.components.WearsicEmptyState
import com.wearsic.app.ui.components.WearsicScreenHeader
import com.wearsic.app.ui.components.WearsicSectionTitle
import com.wearsic.app.ui.components.WearsicSongRow
import com.wearsic.app.ui.components.WearsicSongRowArtwork
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.WearsicError
import com.wearsic.app.ui.theme.WearsicGlassBorder
import com.wearsic.app.ui.theme.WearsicGlassFill
import com.wearsic.app.ui.theme.wearsicHeroCardBrush
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.theme.WearsicTextPrimary
import com.wearsic.app.ui.theme.WearsicTextPrimaryDark
import com.wearsic.app.ui.theme.watchScaled
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicClickable
import com.wearsic.app.ui.util.wearsicRotaryScroll
import com.wearsic.app.ui.viewmodel.LibraryViewModel.RecommendationsUiState
import com.wearsic.app.ui.viewmodel.LibraryViewModel.RadioState

/**
 * MIX — personalized radio & discovery.
 *
 * Built entirely on EXISTING pipes: taste-ranked recommendations (one POST
 * /api/recommendations, 30-min server cache), the auto radio (related-
 * tracks flow via /api/related with the radioState the queue screen already
 * consumes), and a favorites shuffle. Nothing new hits the network.
 */
@Composable
fun MixScreen(
    recommendationsState: RecommendationsUiState,
    favorites: List<Track>,
    recentTracks: List<Track>,
    radioState: RadioState,
    onPlay: (List<Track>, Int) -> Unit,
    onStartRadio: () -> Unit,
    onPlayRadio: (List<Track>) -> Unit = { onPlay(it, 0) },
    onDismissRadio: () -> Unit = {},
    onNavigateToSearch: () -> Unit = {},
    onShuffleFavorites: () -> Unit = {},
    onRefreshRecommendations: () -> Unit,
    onLoadMoreRecommendations: () -> Unit = {},
    /** YouTube Music account mixes (empty when not connected). */
    accountMixes: List<AccountMix> = emptyList(),
    onOpenMix: (String) -> Unit = {},
    mixesLoading: Boolean = false,
    onLoadMoreMixes: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier
            .fillMaxSize()
            .background(WearsicAppBackground)
    ) {
        ScalingLazyColumn(
            state = listState,
            // No auto-centering: the framework otherwise anchors item 1 to the
            // viewport centre, pushing the header (and the clock) off the top
            // of the round face. We pin the list with an explicit content
            // padding instead.
            autoCentering = null,
            modifier = Modifier
                .fillMaxSize()
                .wearsicEntrance()
                .testTag("mix_lazy_column")
                .wearsicRotaryScroll(listState),
            contentPadding = rememberWearsicListContentPadding(it),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                WearsicScreenHeader(
                    title = "Mix",
                    subtitle = "Discovery, tuned to you"
                )
            }

            // ---- Search entry — same glass field as the Search screen, not a
            //      filled accent pill (which read as a plain white bar on the
            //      default palette). Tap opens the real search screen. ----
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = WearsicDimens.TouchTarget)
                        .clip(CircleShape)
                        .background(LocalFlagshipColors.current.glassFill)
                        .border(1.dp, LocalFlagshipColors.current.hairline, CircleShape)
                        .wearsicClickable(onClick = onNavigateToSearch)
                        .padding(horizontal = 12.dp)
                        .testTag("mix_search_button"),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = LocalFlagshipColors.current.textMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Search Music",
                            color = LocalFlagshipColors.current.textMuted,
                            fontFamily = FlagshipBodyFont,
                            // Same size as the real Search screen's placeholder
                            // so both fields read as the same control.
                            fontSize = 11.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            // ---- YouTube Music mixes: album-style cards that OPEN the
            //      track list first (the account's own Mix experience). ----
            if (accountMixes.isNotEmpty()) {
                item {
                    WearsicSectionTitle(label = "Mix")
                }
                itemsIndexed(
                    accountMixes.chunked(2),
                    key = { index, _ -> "acct_mix_row_$index" }
                ) { _, pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(watchScaled(8.dp)),
                        verticalAlignment = Alignment.Top
                    ) {
                        pair.forEach { mix ->
                            WearsicAlbumTile(
                                // Title is the mix NAME ("My Supermix", …) with
                                // the artist line under it, like the YT Music
                                // app; the old code showed only the subtitle.
                                title = mix.title,
                                subtitle = mix.subtitle,
                                artworkUrl = mix.thumbnailUrl,
                                onClick = { onOpenMix(mix.id) },
                                modifier = Modifier.weight(1f),
                                testTag = "account_mix_${mix.id}"
                            )
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
                // Show more: the mixed-for-you page holds more cards than the
                // first batch.
                item {
                    WearsicShowMore(
                        loading = mixesLoading,
                        onClick = onLoadMoreMixes,
                        testTag = "mix_show_more_account",
                    )
                }
                // With a connected account the curated mixes ARE the Mix tab;
                // the engine list below is the signed-out fallback.
                item { Spacer(modifier = Modifier.height(56.dp)) }
                return@ScalingLazyColumn
            }

            // ---- Made for you (taste-ranked) ----
            item {
                WearsicSectionTitle(
                    label = "Made for you",
                    icon = Icons.Rounded.AutoAwesome,
                    iconContentDescription = "Made for you",
                    trailing = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.glassFill)
                                .border(1.dp, LocalFlagshipColors.current.glassBorder, CircleShape)
                                .wearsicClickable(onClick = onRefreshRecommendations)
                                .padding(6.dp)
                                .testTag("mix_refresh_recommendations")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh recommendations",
                                tint = LocalWearsicAccent.current,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                )
            }
            when {
                recommendationsState.isLoading && recommendationsState.tracks.isEmpty() -> {
                    // Same shimmer language as search/recommendations:
                    // pulsing song-row placeholders while the mix extracts,
                    // not a spinner (and load-more keeps the loaded rows).
                    repeat(3) { shimmerIndex ->
                        item(key = "mix_shimmer_$shimmerIndex") {
                            WearsicSearchShimmerRow(modifier = Modifier)
                        }
                    }
                }
                recommendationsState.tracks.isEmpty() -> if (accountMixes.isEmpty()) item {
                    WearsicEmptyState(
                        title = "No mix yet",
                        message = "Play a few songs and this fills up",
                        icon = Icons.Rounded.MusicNote
                    )
                }
                else -> {
                    val mixTracks = recommendationsState.tracks.distinctBy { it.id }
                    itemsIndexed(
                        mixTracks,
                        key = { _, track -> "mix_${track.id}" }
                    ) { index, track ->
                        WearsicSongRow(
                            title = track.title,
                            artist = track.artist,
                            artworkUrl = track.artworkUrl,
                            onClick = { onPlay(mixTracks, index) },
                            testTag = "mix_track_${track.id}"
                        )
                    }
                    // Show more: load a fresh batch and append to the list.
                    item {
                        WearsicShowMore(
                            loading = recommendationsState.isLoading,
                            onClick = onLoadMoreRecommendations,
                            testTag = "mix_show_more_recommendations",
                        )
                    }
                }
            }
            // Tail room so the final row reaches the readable centre.
            item { Spacer(modifier = Modifier.height(56.dp)) }
        }
    }
}

/** Shared "Show more" pill: account mixes and the recommendation list. */
@Composable
internal fun WearsicShowMore(loading: Boolean, onClick: () -> Unit, testTag: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(LocalFlagshipColors.current.surface)
            .border(1.dp, LocalWearsicAccent.current.copy(alpha = 0.35f), CircleShape)
            .wearsicClickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = LocalWearsicAccent.current,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = "Show more",
                    color = LocalFlagshipColors.current.textPrimary,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Auto-radio launcher card with live RadioState translation. */
@Composable
private fun WearsicRadioCard(
    radioState: RadioState,
    hasHistory: Boolean,
    onStartRadio: () -> Unit
) {
    val accent = LocalWearsicAccent.current
    val radius = watchScaled(WearsicDimens.CardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(radius))
            .background(wearsicHeroCardBrush())
            .border(1.dp, LocalFlagshipColors.current.glassBorder, RoundedCornerShape(radius))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onStartRadio
            )
            .padding(horizontal = watchScaled(10.dp), vertical = watchScaled(10.dp))
            .testTag("mix_start_radio"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(watchScaled(34.dp))
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center
        ) {
            when (radioState) {
                is RadioState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.size(watchScaled(16.dp))
                )
                else -> Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(watchScaled(17.dp))
                )
            }
        }
        Spacer(Modifier.width(watchScaled(9.dp)))
        Column(Modifier.weight(1f)) {
            Text(
                text = "Auto radio",
                color = LocalFlagshipColors.current.textPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = when (radioState) {
                    is RadioState.Loading -> "Building your radio…"
                    is RadioState.Error -> radioState.message
                    else -> if (hasHistory) "From your plays & favorites" else "Needs one song first"
                },
                color = if (radioState is RadioState.Error) WearsicError else wearsicSecondaryText(),
                fontSize = 9.sp,
                lineHeight = 10.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Generic mix action card (shuffle favorites). */
@Composable
private fun WearsicMixActionCard(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null
) {
    val accent = LocalWearsicAccent.current
    val radius = watchScaled(WearsicDimens.CardRadius)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(radius))
            .background(wearsicHeroCardBrush())
            .border(1.dp, LocalFlagshipColors.current.glassBorder, RoundedCornerShape(radius))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = watchScaled(10.dp), vertical = watchScaled(9.dp))
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(watchScaled(28.dp))
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.2f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(watchScaled(16.dp))
            )
        }
        Spacer(Modifier.width(watchScaled(8.dp)))
        Text(
            text = label,
            color = LocalFlagshipColors.current.textPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/** One recommendation row on Mix — art, two lines of type, tap = play. */
@Composable
private fun MixTrackRow(
    track: Track,
    source: List<Track>,
    index: Int,
    onClick: (List<Track>, Int) -> Unit
) {
    val accent = LocalWearsicAccent.current
    val radius = watchScaled(WearsicDimens.CardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(radius))
            .background(wearsicHeroCardBrush())
            .border(1.dp, LocalFlagshipColors.current.glassBorder.copy(alpha = 0.6f), RoundedCornerShape(radius))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onClick(source, index) }
            )
            .padding(horizontal = watchScaled(8.dp), vertical = watchScaled(6.dp)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        WearsicSongRowArtwork(
            artworkUrl = track.artworkUrl,
            contentDescription = track.title,
            size = watchScaled(46.dp)
        )
        Spacer(Modifier.width(watchScaled(10.dp)))
        Column(Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = LocalFlagshipColors.current.textPrimary,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = track.artist,
                color = wearsicSecondaryText(),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.Rounded.MusicNote,
            contentDescription = null,
            tint = accent.copy(alpha = 0.75f),
            modifier = Modifier.size(watchScaled(12.dp))
        )
    }
}
