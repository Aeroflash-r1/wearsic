package com.wearsic.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Person
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.ScrollInfoProvider
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyColumnDefaults
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import com.wearsic.app.model.AccountArtistDetail
import com.wearsic.app.model.Track
import com.wearsic.app.ui.components.WearsicAlbumTile
import com.wearsic.app.ui.components.WearsicEmptyState
import com.wearsic.app.ui.components.WearsicPrimaryPillButton
import com.wearsic.app.ui.components.WearsicSectionTitle
import com.wearsic.app.ui.components.WearsicSearchShimmerRow
import com.wearsic.app.ui.components.WearsicSongRow
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.WearsicError
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.theme.watchScaled
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll

/**
 * Real YouTube Music artist catalog: the artist's portrait and every song
 * YouTube lists for them (not the local download grouping).
 */
@Composable
fun ArtistDetailScreen(
    artistId: String,
    artistName: String,
    detail: AccountArtistDetail?,
    isLoading: Boolean,
    errorMessage: String?,
    onLoad: (String) -> Unit,
    onPlayTrack: (List<Track>, Int) -> Unit,
    onOpenAlbum: (id: String, name: String) -> Unit = { _, _ -> },
    onUnsubscribe: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val tracks = remember(detail) { detail?.tracks?.distinctBy { it.id }.orEmpty() }
    val albums = remember(detail) { detail?.albums?.distinctBy { it.id }.orEmpty() }
    // Scroll-driven hero: 1 while the portrait is fully on screen, 0 once it
    // has left. The progress comes from the hero's MEASURED bottom edge (in
    // viewport pixels), written during layout and read only in DRAW-phase
    // graphicsLayer lambdas, so scrolling never recomposes the screen.
    // ScalingLazyColumn's reported item offsets can disagree with what is
    // actually on screen at rest - that used to leave the portrait
    // half-transparent with both the large and compact titles visible.
    var heroBottomPx by remember { mutableFloatStateOf(0f) }
    var heroHeightPx by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(artistId) {
        // Returning from the player recreates this screen: never re-fetch an
        // artist we already hold (that flashed the spinner and lost scroll).
        if (detail?.id != artistId) onLoad(artistId)
    }

    // Wear fades the clock according to item #1's offset. With a full-bleed
    // hero, the first layout can record a larger offset than the resting one,
    // and the clock then sits permanently half-clipped even though the list is
    // at the very top. At the top there is nothing to scroll away, so force the
    // clock fully visible there; below the top the normal scroll-away applies.
    val scrollInfo = remember(listState) {
        val base = ScrollInfoProvider(listState)
        object : ScrollInfoProvider {
            override val isScrollAwayValid: Boolean get() = base.isScrollAwayValid
            override val isScrollable: Boolean get() = base.isScrollable
            override val isScrollInProgress: Boolean get() = base.isScrollInProgress
            override val anchorItemOffset: Float
                get() = if (listState.canScrollBackward) base.anchorItemOffset else 0f
            override val lastItemOffset: Float get() = base.lastItemOffset
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    // A full-bleed banner just under half the face's height.
    val heroHeight = maxHeight * 0.42f
    val screenWidth = maxWidth
    ScreenScaffold(
        scrollInfoProvider = scrollInfo,
        scrollIndicator = { ScrollIndicator(listState) },
        modifier = Modifier
            .fillMaxSize()
            .background(WearsicAppBackground)
    ) {
        ScalingLazyColumn(
            state = listState,
            autoCentering = null,
            // No edge scaling: a 0.8 scale at the top inset the full-bleed
            // banner on all sides, which read as a notch around the clock.
            // 1f keeps the hero truly edge to edge.
            scalingParams = ScalingLazyColumnDefaults.scalingParams(edgeScale = 1f, edgeAlpha = 1f),
            modifier = Modifier
                .fillMaxSize()
                .wearsicEntrance()
                .wearsicRotaryScroll(listState),
            // Full-bleed hero: no top inset, so the portrait starts at y=0
            // behind the clock. This also keeps Wear's scroll-away anchor at 0
            // at rest; a top inset was being counted as a permanent scroll,
            // which left the clock clipped even when the list was at the top.
            contentPadding = rememberWearsicListContentPadding(it, topOverride = 0.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ---- Portrait + name ----
            // Full-bleed banner: edge to edge (requiredWidth cancels the
            // list's side padding), no card, no border, no square crop. The
            // name sits on a bottom scrim, Apple Music-style.
            item {
                Box(
                    modifier = Modifier
                        .requiredWidth(screenWidth)
                        .height(heroHeight)
                        .onGloballyPositioned { coords ->
                            heroBottomPx = coords.positionInParent().y + coords.size.height
                            heroHeightPx = coords.size.height.toFloat().coerceAtLeast(1f)
                        }
                        .graphicsLayer {
                            val progress = (heroBottomPx / heroHeightPx).coerceIn(0f, 1f)
                            alpha = progress
                            translationY = -(1f - progress) * size.height * 0.35f
                        }
                ) {
                    val portrait = detail?.thumbnailUrl
                    if (!portrait.isNullOrBlank()) {
                        AsyncImage(
                            model = portrait,
                            contentDescription = detail?.name ?: artistName,
                            contentScale = ContentScale.Crop,
                            // YouTube's artist banners are concert stills shot
                            // low-key: without a lift the portrait reads as a
                            // black block on OLED. Slight gain + offset keeps
                            // the subject visible under the name scrim.
                            colorFilter = ColorFilter.colorMatrix(
                                ColorMatrix(
                                    floatArrayOf(
                                        1.25f, 0f, 0f, 0f, 12f,
                                        0f, 1.25f, 0f, 0f, 12f,
                                        0f, 0f, 1.25f, 0f, 12f,
                                        0f, 0f, 0f, 1f, 0f
                                    )
                                )
                            ),
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(LocalFlagshipColors.current.surface),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = LocalWearsicAccent.current,
                                modifier = Modifier.size(watchScaled(44.dp))
                            )
                        }
                    }
                    // Scrim so the name stays readable on any artwork. Kept
                    // light: the banner is already dark, and a heavy scrim
                    // turned the portrait into a black block.
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(
                                Brush.verticalGradient(
                                    0.55f to Color.Transparent,
                                    1f to Color.Black.copy(alpha = 0.68f)
                                )
                            )
                    )
                    // Top scrim: the banner runs edge to edge under the
                    // system clock, so darken the very top to keep the time
                    // legible on bright artwork. Soft, since the clock is now
                    // plain text (no background pill) and the artwork must
                    // stay visible behind it.
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(heroHeight * 0.24f)
                            .background(
                                Brush.verticalGradient(
                                    0f to Color.Black.copy(alpha = 0.35f),
                                    1f to Color.Transparent
                                )
                            )
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(start = 20.dp, end = 20.dp, bottom = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = detail?.name ?: artistName,
                            color = Color.White,
                            fontSize = 17.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        detail?.subtitle?.let { subtitle ->
                            Text(
                                text = subtitle,
                                color = Color.White.copy(alpha = 0.75f),
                                fontSize = 9.sp,
                                lineHeight = 12.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            when {
                isLoading -> items(3) {
                    WearsicSearchShimmerRow(
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
                errorMessage != null -> item {
                    WearsicEmptyState(
                        title = "Could not load artist",
                        message = errorMessage,
                        icon = Icons.Rounded.Person
                    )
                }
                tracks.isEmpty() -> item {
                    WearsicEmptyState(
                        title = "No songs found",
                        message = "YouTube Music returned no songs for this artist.",
                        icon = Icons.Rounded.Person
                    )
                }
                else -> {
                    if (albums.isNotEmpty()) {
                        item {
                            WearsicSectionTitle(label = "Albums & singles")
                        }
                        itemsIndexed(albums.chunked(2), key = { index, _ -> "artist_album_row_$index" }) { _, pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                pair.forEach { album ->
                                    WearsicAlbumTile(
                                        title = album.title,
                                        subtitle = album.subtitle,
                                        artworkUrl = album.thumbnailUrl,
                                        onClick = { onOpenAlbum(album.id, album.title) },
                                        modifier = Modifier.weight(1f),
                                        testTag = "artist_album_${album.id}"
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    item {
                        WearsicSectionTitle(label = "Songs")
                    }
                    itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
                        WearsicSongRow(
                            title = track.title,
                            artist = track.artist,
                            artworkUrl = track.artworkUrl,
                            onClick = { onPlayTrack(tracks, index) },
                            testTag = "artist_song_${track.id}"
                        )
                    }
                }
            }

            if (onUnsubscribe != null && !isLoading) {
                item {
                    WearsicPrimaryPillButton(
                        label = "Unsubscribe",
                        icon = Icons.Rounded.Person,
                        onClick = onUnsubscribe,
                        backgroundColor = LocalFlagshipColors.current.surface,
                        contentColor = WearsicError,
                        testTag = "artist_unsubscribe"
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(56.dp)) }
        }
    }
    // Compact title fades IN only once the hero is mostly gone (Apple Music
    // large-title behaviour). The old 1:1 cross-fade showed BOTH names at once
    // in the middle zone, which read as a duplicate title.
    Text(
        text = detail?.name ?: artistName,
        color = LocalFlagshipColors.current.textPrimary,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = watchScaled(22.dp), start = 40.dp, end = 40.dp)
            .graphicsLayer {
                val progress = (heroBottomPx / heroHeightPx).coerceIn(0f, 1f)
                alpha = ((1f - progress) * 2f - 1f).coerceIn(0f, 1f)
            }
            .testTag("artist_compact_title")
    )
    }
}
