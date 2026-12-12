package com.wearsic.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil.compose.SubcomposeAsyncImage
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.wearsic.app.ui.components.WearsicScreenHeader
import com.wearsic.app.ui.components.WearsicSectionTitle
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.WearsicDisplayFont
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll
import com.wearsic.app.ui.viewmodel.StatsCalculator
import com.wearsic.app.ui.viewmodel.StatsUiState
import java.util.Locale
import kotlin.math.roundToInt

/** "12,345" — locale-stable grouping (never the device default digits). */
private fun statsCount(value: Long): String = String.format(Locale.US, "%,d", value)

/** Correct singular/plural for stat captions ("1 play", "2 plays"). */
private fun playsWord(count: Long): String = if (count == 1L) "play" else "plays"

/**
 * Statistics: plays, top artists, and the weekly digest — hero count-up,
 * animated 7-day chart, and proportional top-artist bars. Numbers come
 * from the play-event history (StatsCalculator); this screen only draws.
 */
@Composable
internal fun StatsScreen(
    stats: StatsUiState,
    modifier: Modifier = Modifier,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val accent = LocalWearsicAccent.current
    val colors = LocalFlagshipColors.current

    ScreenScaffold(
        timeText = { },
        modifier = modifier.fillMaxSize().background(WearsicAppBackground),
    ) { scaffoldPadding ->
        ScalingLazyColumn(
            state = listState,
            autoCentering = null,
            modifier = Modifier
                .fillMaxSize()
                .wearsicEntrance()
                .wearsicRotaryScroll(listState)
                .testTag("stats_screen"),
            contentPadding = rememberWearsicListContentPadding(scaffoldPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                WearsicScreenHeader(
                    title = "Statistics",
                    subtitle = if (stats.hasAnyPlays) {
                        "${statsCount(stats.totalPlays)} ${playsWord(stats.totalPlays)} all time"
                    } else {
                        "Your week in music"
                    },
                )
            }

            if (!stats.hasAnyPlays) {
                item { StatsEmptyState() }
            } else {
                // ── Weekly digest hero ──────────────────────────────────
                item {
                    WeeklyDigestHero(stats = stats, accent = accent)
                }

                // ── Last 7 days chart ───────────────────────────────────
                item {
                    WeekChartCard(stats = stats, accent = accent)
                }

                // ── Top artists ─────────────────────────────────────────
                item {
                    WearsicSectionTitle(
                        label = "Top artists",
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
                items(stats.topArtists.size.coerceAtMost(5), key = { index -> "stats_artist_$index" }) { index ->
                    val entry = stats.topArtists[index]
                    val maxPlays = stats.topArtists.firstOrNull()?.plays ?: 1
                    TopArtistRow(
                        rank = index + 1,
                        artist = entry.artist,
                        plays = entry.plays,
                        fraction = if (maxPlays > 0) entry.plays.toFloat() / maxPlays else 0f,
                        accent = accent,
                        testTag = "stats_artist_${entry.artist.hashCode().mod(100000)}",
                    )
                }

                // ── Most played + lifetime strip ────────────────────────
                if (stats.topSongTitle != null) {
                    item {
                        MostPlayedRow(stats = stats, accent = accent)
                    }
                }
                item {
                    LifetimeStrip(stats = stats, accent = accent)
                }
                item {
                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun WeeklyDigestHero(stats: StatsUiState, accent: Color) {
    var animatedPlays by remember { mutableIntStateOf(0) }
    LaunchedEffect(stats.playsThisWeek) {
        val anim = Animatable(0f)
        anim.animateTo(stats.playsThisWeek.toFloat(), tween(durationMillis = 750, easing = FastOutSlowInEasing)) {
            animatedPlays = value.roundToInt()
        }
    }
    val cardShape = RoundedCornerShape(WearsicDimens.CardRadius)
    // Palette text (not hardcoded white): honors the user's text-colour
    // tint and stays legible if the accent gradient runs light.
    val colors = LocalFlagshipColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(cardShape)
            .background(
                Brush.linearGradient(
                    listOf(accent.copy(alpha = 0.34f), accent.copy(alpha = 0.10f), Color.Transparent),
                )
            )
            .border(1.dp, accent.copy(alpha = 0.45f), cardShape)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("stats_week_hero"),
    ) {
        Text(
            text = "THIS WEEK",
            color = accent,
            fontFamily = WearsicDisplayFont,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = statsCount(animatedPlays.toLong()),
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 34.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.testTag("stats_week_plays"),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "${playsWord(animatedPlays.toLong())} this week",
                color = colors.textSecondary,
                fontFamily = WearsicDisplayFont,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(bottom = 5.dp),
            )
        }
        // Week-over-week change on its OWN line — full wording, never
        // squeezed beside the big number where it wrapped or clipped.
        if (stats.playsLastWeek > 0) {
            val delta = stats.weekDelta
            val deltaColor = when {
                delta > 0 -> Color(0xFF6EE7A8)
                delta < 0 -> Color(0xFFFF8F9C)
                else -> colors.textSecondary
            }
            Text(
                text = when {
                    delta > 0 -> "+$delta vs last week"
                    delta < 0 -> "${-delta} fewer than last week"
                    else -> "Same as last week"
                },
                color = deltaColor,
                fontFamily = WearsicDisplayFont,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        if (stats.topArtistThisWeek != null) {
            // Stacked eyebrow + name: the old single line ("Top artist —
            // Sai Abhyankkar") ellipsized the name mid-word at card width.
            Text(
                text = "TOP ARTIST",
                color = colors.textMuted,
                fontFamily = WearsicDisplayFont,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = stats.topArtistThisWeek,
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("stats_top_artist_week"),
            )
        }
        Text(
            text = "${StatsCalculator.formatMinutes(stats.minutesThisWeek)} of listening",
            color = colors.textMuted,
            fontFamily = WearsicDisplayFont,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun WeekChartCard(stats: StatsUiState, accent: Color) {
    val colors = LocalFlagshipColors.current
    val cardShape = RoundedCornerShape(WearsicDimens.CardRadius)
    val maxPlays = (stats.last7Days.maxOfOrNull { it.plays } ?: 1).coerceAtLeast(1)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(cardShape)
            .background(colors.surface.copy(alpha = 0.55f))
            .border(1.dp, colors.hairline, cardShape)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("stats_week_chart"),
    ) {
        Text(
            text = "LAST 7 DAYS",
            color = accent,
            fontFamily = WearsicDisplayFont,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
        )
        Spacer(modifier = Modifier.height(10.dp))
        // One equal column per day: bar AND label share the column, so the
        // label sits exactly under its bar at any width. Labels are the
        // narrow day letters — the old layout substituted the full word
        // "Today" into a 22dp slot, which wrapped onto a second line and
        // broke the chart's baseline. Today is marked with the accent bar
        // plus a dot under its letter instead.
        Row(modifier = Modifier.fillMaxWidth()) {
            stats.last7Days.forEachIndexed { index, day ->
                val fraction = if (day.plays > 0) day.plays.toFloat() / maxPlays else 0f
                val barHeight by animateDpAsState(
                    targetValue = (fraction * 46).dp,
                    animationSpec = tween(durationMillis = 550, delayMillis = index * 60, easing = FastOutSlowInEasing),
                    label = "statsBar$index",
                )
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Bar track: the quiet full-height slot a zero-play day
                    // leaves empty, so zeroes read as "nothing" instead of
                    // a stub bar that looks like a small value.
                    Box(
                        modifier = Modifier
                            .width(13.dp)
                            .height(56.dp)
                            .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 3.dp, bottomEnd = 3.dp))
                            .background(Color.White.copy(alpha = 0.07f)),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        if (day.plays > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(barHeight)
                                    .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 3.dp, bottomEnd = 3.dp))
                                    .background(if (day.isToday) accent else Color.White.copy(alpha = 0.42f)),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(5.dp))
                    Text(
                        text = day.label,
                        color = if (day.isToday) accent else wearsicSecondaryText(),
                        fontFamily = WearsicDisplayFont,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // Today marker in a fixed-height slot (present for every
                    // day) so all labels stay on one baseline.
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(3.dp)
                            .clip(CircleShape)
                            .background(if (day.isToday) accent else Color.Transparent),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopArtistRow(
    rank: Int,
    artist: String,
    plays: Int,
    fraction: Float,
    accent: Color,
    testTag: String,
) {
    val colors = LocalFlagshipColors.current
    val widthFraction by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 650, delayMillis = rank * 70, easing = FastOutSlowInEasing),
        label = "statsArtistBar$rank",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(RoundedCornerShape(WearsicDimens.CardRadius))
            .background(colors.surfaceRaised)
            .border(1.dp, colors.hairline, RoundedCornerShape(WearsicDimens.CardRadius))
            .padding(horizontal = 10.dp, vertical = 9.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Circled rank: the leader gets the accent fill, the rest sit in a
        // quiet medallion — a clear, compact hierarchy at a glance.
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (rank == 1) accent else Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = rank.toString(),
                color = if (rank == 1) Color.Black else wearsicSecondaryText(),
                fontFamily = WearsicDisplayFont,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        // Name gets the FULL text width on its own line (the old layout
        // squeezed it beside a stacked count column and ellipsized long
        // names mid-word); the count sits at the end of the bar line.
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = artist,
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(5.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.08f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(widthFraction)
                            .height(5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(accent),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${statsCount(plays.toLong())} ${playsWord(plays.toLong())}",
                    color = wearsicSecondaryText(),
                    fontFamily = WearsicDisplayFont,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun MostPlayedRow(stats: StatsUiState, accent: Color) {
    val colors = LocalFlagshipColors.current
    val shape = RoundedCornerShape(WearsicDimens.CardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.hairline, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("stats_top_song"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The song's actual photo when we have it; the note medallion
        // while it loads, on error, or for pre-artwork history rows.
        if (stats.topSongArtworkUrl.isNotBlank()) {
            val artShape = RoundedCornerShape(WearsicDimens.ArtRadius)
            SubcomposeAsyncImage(
                model = stats.topSongArtworkUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                loading = { TopSongArtworkFallback(accent) },
                error = { TopSongArtworkFallback(accent) },
                modifier = Modifier
                    .size(40.dp)
                    .clip(artShape)
                    .border(1.dp, colors.hairline, artShape),
            )
        } else {
            TopSongArtworkFallback(accent)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "MOST PLAYED",
                color = wearsicSecondaryText(),
                fontFamily = WearsicDisplayFont,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = stats.topSongTitle ?: "",
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                // Artist · plays · streak (streak last, first to ellipsize
                // on narrow faces). The old trailing streak pill starved
                // this column to ~30dp, crushing title/subtitle to single
                // characters; the "Most played" prefix moved to the
                // eyebrow above so the count stays visible.
                text = buildString {
                    val artist = stats.topSongArtist?.trim().orEmpty()
                    if (artist.isNotEmpty()) append(artist).append(" · ")
                    append(statsCount(stats.topSongPlays.toLong()))
                    append(' ')
                    append(playsWord(stats.topSongPlays.toLong()))
                    if (stats.streakDays > 1) {
                        append(" · ")
                        append(stats.streakDays)
                        append("-day streak")
                    }
                },
                color = wearsicSecondaryText(),
                fontFamily = WearsicDisplayFont,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TopSongArtworkFallback(accent: Color) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(accent.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.MusicNote,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun LifetimeStrip(stats: StatsUiState, accent: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LifetimeChip(
            value = statsCount(stats.totalPlays),
            label = "Plays",
            modifier = Modifier.weight(1f),
        )
        LifetimeChip(
            value = StatsCalculator.formatMinutes(stats.minutesAllTime),
            label = "Listening",
            modifier = Modifier.weight(1f),
        )
        LifetimeChip(
            value = "${stats.activeDaysThisWeek}/7",
            // "Days" (was "Active days"): the long label ellipsized in-chip.
            label = "Days",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun LifetimeChip(value: String, label: String, modifier: Modifier = Modifier) {
    val colors = LocalFlagshipColors.current
    val shape = RoundedCornerShape(WearsicDimens.CardRadius)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.hairline, shape)
            .padding(horizontal = 3.dp, vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            color = colors.textPrimary,
            fontFamily = WearsicDisplayFont,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = label,
            color = wearsicSecondaryText(),
            fontFamily = WearsicDisplayFont,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun StatsEmptyState() {
    val accent = LocalWearsicAccent.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 26.dp, bottom = 20.dp)
            .testTag("stats_empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Nothing here yet",
            color = LocalFlagshipColors.current.textPrimary,
            fontFamily = WearsicDisplayFont,
            fontSize = 16.sp,
            fontWeight = FontWeight.ExtraBold,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Play some music and your week in music will show up here.",
            color = wearsicSecondaryText(),
            fontFamily = WearsicDisplayFont,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}
