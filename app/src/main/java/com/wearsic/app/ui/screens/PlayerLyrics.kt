package com.wearsic.app.ui.screens

import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import com.wearsic.app.model.LyricsMode
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicGlassBorder
import com.wearsic.app.ui.theme.WearsicGlassFill
import com.wearsic.app.ui.viewmodel.LyricsViewModel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.StartOffsetType
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Language
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import com.wearsic.app.ui.components.WearsicMarqueeText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.tooling.preview.Preview
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.tooling.preview.devices.WearDevices
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.wearsic.app.model.PlaybackUiState
import com.wearsic.app.model.Track
import com.wearsic.app.ui.theme.WearsicBlack
import com.wearsic.app.ui.theme.WearsicBodyFont
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.WearsicDisplayFont
import com.wearsic.app.ui.theme.WearsicSurface
import com.wearsic.app.ui.theme.WearsicSurfaceBorder
import com.wearsic.app.ui.theme.WearsicSurfaceRaised
import com.wearsic.app.ui.theme.WearsicTextMuted
import com.wearsic.app.ui.theme.WearsicTheme
import com.wearsic.app.ui.theme.rememberWatchScale
import com.wearsic.app.ui.theme.watchScaled
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.util.ArtworkColors
import com.wearsic.app.ui.util.LocalRotaryDirectionInverted
import com.wearsic.app.ui.util.RotaryVolumeAccumulator
import com.wearsic.app.ui.util.extractArtworkColors
import com.wearsic.app.ui.util.rememberCompositionActive
import com.wearsic.app.ui.util.rememberSystemVolumeState
import com.wearsic.app.ui.util.wearsicClickable
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll
import com.wearsic.app.ui.util.wearsicRotaryVolumePixels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Extracted verbatim from PlayerScreen.kt (fullscreen lyrics page).
/**
 * THE fullscreen lyrics page. The active line is auto-centered by MEASURED
 * position (onGloballyPositioned) at the watch screen's true vertical center
 * (clamped safely below the header for tall multi-line wraps), so highlighted
 * lyrics sit across the widest chord of the round display rather than drifting
 * toward the bottom bezel. Manual scrolling (touch, bezel) always wins:
 * auto-centering pauses while any scroll is in progress, and resumes on the
 * next line change.
 */
@Composable
internal fun LyricsFullscreen(
    track: Track,
    lyricsState: LyricsViewModel.LyricsUiState,
    activeIndex: Int,
    scrollState: androidx.compose.foundation.ScrollState,
    colors: ArtworkColors,
    onExit: () -> Unit,
    onRetry: () -> Unit,
    /** Seek to a lyric line's timestamp when the user taps it. */
    onSeekTo: (Long) -> Unit = {},
    /** English-translation toggle; default keeps old callers working. */
    onTranslate: () -> Unit = {},
) {
    val backdrop = if (colors.fromArtwork) {
        lerp(colors.backdrop, colors.accentStrong, 0.12f)
    } else {
        colors.backdrop
    }
    val activeColor = if (colors.fromArtwork) {
        lerp(colors.accent, Color.White, 0.10f)
    } else {
        Color.White
    }
    val synced = lyricsState.mode == com.wearsic.app.model.LyricsMode.Synced &&
        lyricsState.lines.isNotEmpty()
    val density = LocalDensity.current

    // ── English toggle ─────────────────────────────────────────────────
    // One target only: English. Tap shows each line's English translation
    // UNDER the original (timestamps untouched, so sync and tap-to-seek
    // keep working); tap again hides them.
    //
    // The pill itself is TRANSIENT: hidden by default so it never blocks
    // the lyrics. Tapping the "Lyrics" HEADING at the top — and only the
    // heading — flashes it for two seconds (long enough to tap it).
    // Tapping any lyric line (first, front, back, or the active headline
    // line) just seeks, exactly as before, with nothing appearing.
    // Tapping the pill re-flashes the timer so its Translating/failed state
    // stays readable. It renders as a floating overlay — zero layout
    // impact on the body or centering.
    val hasLyricsLines = lyricsState.lines.isNotEmpty() &&
        lyricsState.mode != com.wearsic.app.model.LyricsMode.Unavailable
    val translationActive = lyricsState.translationTarget != null
    var translatePillVisible by remember { mutableStateOf(false) }
    var translatePillFlashEpoch by remember { mutableIntStateOf(0) }
    LaunchedEffect(translatePillFlashEpoch) {
        if (translatePillFlashEpoch > 0) {
            translatePillVisible = true
            delay(2_000)
            translatePillVisible = false
        }
    }

    // Framework rotary owns the crown while the lyrics are open: the notch
    // scrolls this body (framework routing, short per-step haptics) exactly
    // like a built-in app. Taking focus here also blocks the bezel from
    // reaching Now Playing / Actions behind the sheet.
    val lyricsRotaryFocus = remember { FocusRequester() }

    // Root-space vertical center of the entire watch face, used so the active
    // lyric sits dead-center on the screen rather than in the lower third.
    var screenCenterY by remember { mutableFloatStateOf(Float.NaN) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .hierarchicalFocusGroup(active = true)
            .background(backdrop)
            .onGloballyPositioned { c ->
                screenCenterY = c.boundsInRoot().center.y
            }
            .testTag("lyrics_screen"),
    ) {
        // Soft accent glow from the top edge.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(colors.accent.copy(alpha = 0.14f), Color.Transparent),
                    )
                )
        )

        Column(modifier = Modifier.fillMaxSize()) {
            // Compact header: truly centered "Lyrics" title + 48dp exit button
            // on the trailing chord.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp)
                    .padding(top = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Lyrics",
                    color = if (colors.fromArtwork) colors.accent else Color.White.copy(alpha = 0.9f),
                    fontFamily = WearsicDisplayFont,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    maxLines = 1,
                    // The ONE tap target that flashes the English pill:
                    // the heading itself. Generous padding inside the
                    // clickable so a fingertip on the word always lands.
                    modifier = Modifier
                        .wearsicClickable(
                            pressedScale = 0.96f,
                            onClick = { translatePillFlashEpoch++ },
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("lyrics_heading"),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        // Slightly closer to the centred "Lyrics" title
                        // (12dp in from the trailing chord).
                        .offset(x = (-12).dp)
                        .size(WearsicDimens.TouchTarget)
                        .wearsicClickable(onClick = onExit)
                        .testTag("lyrics_back_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Back to Now Playing",
                        tint = Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // Sync-mode caption: synced lyrics highlight the singing line,
            // plain lyrics never move — this tiny label is how the wearer
            // tells timed from untimed without guessing (muted, same type
            // family as the rest of the chrome, zero layout drama: the
            // body below measures its own top at runtime).
            val syncCaption = when {
                lyricsState.isLoading || lyricsState.errorMessage != null -> null
                synced -> "Synced"
                lyricsState.mode == LyricsMode.Plain -> "Untimed lyrics"
                else -> null
            }
            if (syncCaption != null) {
                Text(
                    text = syncCaption,
                    color = Color.White.copy(alpha = 0.45f),
                    fontFamily = WearsicBodyFont,
                    fontSize = 9.sp,
                    lineHeight = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                )
            }

            // The lyrics body — a BoxWithConstraints so spacer sizing and
            // header clearance use the REAL body height.
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val bodyPx = with(density) { maxHeight.toPx() }

                // Unclipped Y center of the ACTIVE row inside the scrollable
                // Column content, reported by its onGloballyPositioned on every
                // layout. Using positionInParent() avoids viewport clipping from
                // verticalScroll (which shrinks or zeros boundsInRoot() when the
                // active line starts partially or wholly offscreen).
                var activeRowCenterInContentY by remember { mutableFloatStateOf(Float.NaN) }
                var activeRowHeightPx by remember { mutableFloatStateOf(0f) }
                var activeRowEpoch by remember { mutableIntStateOf(-1) }

                // Root-space Y where the body begins (directly below header).
                var bodyTopInRoot by remember { mutableFloatStateOf(0f) }

                val centerOffsetInBody = if (!screenCenterY.isNaN() && bodyTopInRoot > 0f) {
                    (screenCenterY - bodyTopInRoot).coerceAtLeast(0f)
                } else {
                    bodyPx * 0.34f
                }
                val topSpacerPx = (centerOffsetInBody - with(density) { 12.dp.toPx() })
                    .coerceAtLeast(bodyPx * 0.16f)
                val bottomSpacerPx = (bodyPx - centerOffsetInBody + with(density) { 20.dp.toPx() })
                    .coerceAtLeast(bodyPx * 0.68f)

                // Auto-center the active line at the watch screen's true center
                // (clamped below header clearance for tall wrapped rows).
                LaunchedEffect(
                    activeIndex,
                    synced,
                    track.id,
                    lyricsState.lines.size,
                    // Toggling English changes row heights; re-center so the
                    // active line (now two lines tall) stays dead-center.
                    lyricsState.translationLines,
                    topSpacerPx.roundToInt(),
                ) {
                    if (!synced || activeIndex < 0) {
                        return@LaunchedEffect
                    }
                    var attempt = 0
                    while (attempt < 2) {
                        attempt++
                        var settleFrames = 0
                        while (scrollState.isScrollInProgress && settleFrames < 90) {
                            withFrameNanos { }
                            settleFrames++
                        }
                        var measureFrames = 0
                        while ((activeRowEpoch != activeIndex || bodyTopInRoot <= 0f || screenCenterY.isNaN()) && measureFrames < 12) {
                            withFrameNanos { }
                            measureFrames++
                        }
                        val contentCenterY = activeRowCenterInContentY
                        if (bodyTopInRoot <= 0f || screenCenterY.isNaN() || activeRowEpoch != activeIndex || contentCenterY.isNaN()) {
                            if (attempt == 1) {
                                delay(300)
                                continue
                            }
                            return@LaunchedEffect
                        }
                        val rowY = bodyTopInRoot + contentCenterY - scrollState.value.toFloat()
                        val clearanceTop = bodyTopInRoot + with(density) { 6.dp.toPx() }
                        val safeAnchorY = maxOf(
                            screenCenterY,
                            clearanceTop + activeRowHeightPx / 2f
                        )
                        val target = lyricsAutoCenterTarget(
                            currentValue = scrollState.value,
                            maxValue = scrollState.maxValue,
                            rowCenterY = rowY,
                            anchorY = safeAnchorY,
                        )
                        if (target != scrollState.value) {
                            runCatching {
                                scrollState.animateScrollTo(
                                    target,
                                    tween(340, easing = FastOutSlowInEasing),
                                )
                            }
                        }
                        return@LaunchedEffect
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 38.dp)
                        .onGloballyPositioned { c ->
                            bodyTopInRoot = c.boundsInRoot().top
                        }
                        .requestFocusOnHierarchyActive()
                        .rotaryScrollable(
                            RotaryScrollableDefaults.behavior(
                                scrollState,
                                null,
                                true,
                            ),
                            lyricsRotaryFocus,
                            LocalRotaryDirectionInverted.current,
                        )
                        .pointerInput(track.id) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                var total = 0f
                                var last = down.position.y
                                while (true) {
                                    val e = awaitPointerEvent(PointerEventPass.Initial)
                                    val c = e.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!c.pressed) break
                                    val dy = c.position.y - last
                                    last = c.position.y
                                    total = if (dy > 0f) total + dy else 0f
                                    if (total > LYRICS_EXIT_DRAG_PX && scrollState.value <= 8f) {
                                        c.consume()
                                        onExit()
                                        break
                                    }
                                }
                            }
                        },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState),
                    ) {
                        val bodyHeight = with(density) { bodyPx.toDp() }
                        when {
                            lyricsState.isLoading -> {
                                LyricsLoading(bodyHeight)
                            }
                            lyricsState.errorMessage != null -> {
                                LyricsPlaceholder(
                                    message = lyricsState.errorMessage ?: "Could not load lyrics",
                                    isError = !lyricsState.isOffline,
                                    isOffline = lyricsState.isOffline,
                                    onRetry = onRetry,
                                    bodyHeight = bodyHeight,
                                )
                            }
                            lyricsState.mode == com.wearsic.app.model.LyricsMode.Unavailable -> {
                                LyricsPlaceholder(
                                    "No lyrics found for this song",
                                    isError = false,
                                    onRetry = onRetry,
                                    bodyHeight = bodyHeight,
                                )
                            }
                            lyricsState.mode == com.wearsic.app.model.LyricsMode.Plain -> {
                                Spacer(modifier = Modifier.height(12.dp))
                                lyricsState.lines.forEachIndexed { index, line ->
                                    val english = distinctEnglishTranslation(
                                        line.text,
                                        lyricsState.translationLines?.getOrNull(index),
                                    )
                                    Text(
                                        text = line.text,
                                        color = Color.White.copy(alpha = 0.80f),
                                        fontFamily = WearsicBodyFont,
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = if (english != null) 1.dp else 8.dp),
                                    )
                                    if (english != null) {
                                        Text(
                                            text = english,
                                            color = Color.White.copy(alpha = 0.48f),
                                            fontFamily = WearsicBodyFont,
                                            fontStyle = FontStyle.Italic,
                                            fontSize = 11.sp,
                                            lineHeight = 14.sp,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(bottom = 8.dp),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(48.dp))
                            }
                            else -> {
                                Spacer(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(with(density) { topSpacerPx.toDp() })
                                )
                                lyricsState.lines.forEachIndexed { index, line ->
                                    SyncedLyricLine(
                                        text = line.text,
                                        active = index == activeIndex,
                                        activeColor = activeColor,
                                        timeMs = line.timeMs,
                                        onClick = { timeMs ->
                                            onSeekTo(timeMs)
                                        },
                                        translationText = lyricsState.translationLines?.getOrNull(index),
                                        modifier = if (index == activeIndex) {
                                            Modifier.onGloballyPositioned { c ->
                                                val h = c.size.height.toFloat()
                                                activeRowCenterInContentY = c.positionInParent().y + h / 2f
                                                activeRowHeightPx = h
                                                activeRowEpoch = index
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                }
                                Spacer(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(with(density) { bottomSpacerPx.toDp() })
                                )
                            }
                        }
                    }
                }
            }
        }

        // Transient English pill: floating overlay under the header, shown
        // only for 2 seconds after a tap on the "Lyrics" heading. Not part
        // of the layout — the lyrics underneath never shift, re-center, or
        // lose a line to it.
        if (hasLyricsLines) {
            AnimatedVisibility(
                visible = translatePillVisible,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(160)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 58.dp),
            ) {
                val pillContent = when {
                    translationActive -> Color.Black
                    lyricsState.translationFailed -> Color(0xFFFF8FA3)
                    else -> Color.White.copy(alpha = 0.88f)
                }
                // Green = already English (nothing to translate); accent =
                // translations on screen; translucent = off.
                val pillFill = when {
                    lyricsState.translationAlreadyEnglish -> Color(0xFF62D68C)
                    translationActive -> colors.accent
                    else -> Color.White.copy(alpha = 0.10f)
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(pillFill)
                        .border(
                            1.dp,
                            if (lyricsState.translationAlreadyEnglish) pillFill
                            else if (translationActive) colors.accent
                            else Color.White.copy(alpha = 0.16f),
                            RoundedCornerShape(50),
                        )
                        .wearsicClickable(
                            enabled = !lyricsState.isTranslating,
                            pressedScale = 0.96f,
                            onClick = {
                                onTranslate()
                                // Re-flash: keep the pill up 2 more seconds so
                                // the Translating…/failed state stays readable.
                                translatePillFlashEpoch++
                            },
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("lyrics_translate_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Language,
                        contentDescription = "Show English translation",
                        tint = pillContent,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = when {
                            lyricsState.isTranslating -> "Translating…"
                            lyricsState.translationFailed && !translationActive ->
                                "Translation failed"
                            else -> "English"
                        },
                        color = pillContent,
                        fontFamily = WearsicDisplayFont,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.3.sp,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

private val lyricWhitespace = Regex("\\s+")

/**
 * The English line to show under [original], or null when there is nothing
 * new to show: blank, or a pass-through (English lines come back from the
 * translator unchanged apart from casing/punctuation — repeating them
 * under themselves would just be noise on mixed-language songs).
 */
private fun distinctEnglishTranslation(original: String, translation: String?): String? {
    val english = translation?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
    fun normalized(value: String): String = value
        .trim()
        .lowercase()
        .replace(lyricWhitespace, " ")
        .trimEnd('.', ',', '!', '?', ';', ':', '…', '"', '\'', '”', ')')
    return if (normalized(english) == normalized(original)) null else english
}

@Composable
private fun SyncedLyricLine(
    text: String,
    active: Boolean,
    activeColor: Color,
    timeMs: Long? = null,
    onClick: ((Long) -> Unit)? = null,
    translationText: String? = null,
    modifier: Modifier = Modifier,
) {
    // NATURAL heights: the old fixed 32dp row assumed a uniform pitch
    // (it fed the centering math) and clipped wrapped lines mid-glyph on
    // the round face. Padding-driven spacing keeps a stable gap while the
    // text sizes the row. Static colours — no per-line animators, so a
    // line change never animates the whole column frame-by-frame.
    val haptic = LocalHapticFeedback.current
    // Always-latest seek handler (rememberUpdatedState), so a tap always
    // seeks with this line's current callback. Lyric-line taps ONLY seek —
    // the English pill flashes solely from the "Lyrics" heading.
    val latestOnClick by rememberUpdatedState(onClick)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = LYRICS_ROW_GAP / 2)
            .wearsicClickable(
                enabled = timeMs != null && onClick != null,
                pressedScale = 0.98f,
            ) {
                if (timeMs != null && latestOnClick != null) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    latestOnClick?.invoke(timeMs)
                }
            }
            .then(if (active) Modifier.testTag("lyrics_active_line") else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = text,
                color = if (active) activeColor else Color.White.copy(alpha = 0.55f),
                fontFamily = if (active) WearsicDisplayFont else WearsicBodyFont,
                fontSize = (if (active) 16 else 13).sp,
                fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Normal,
                lineHeight = if (active) 19.sp else 15.5.sp,
                maxLines = if (active) 3 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            // English translation directly under its original line — smaller
            // and quieter, so the original stays the focus and sync keeps
            // following the original timestamps.
            distinctEnglishTranslation(text, translationText)?.let { english ->
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = english,
                    color = if (active) activeColor.copy(alpha = 0.78f)
                    else Color.White.copy(alpha = 0.42f),
                    fontFamily = WearsicBodyFont,
                    fontStyle = FontStyle.Italic,
                    fontSize = (if (active) 11.5 else 10.5).sp,
                    fontWeight = FontWeight.Normal,
                    lineHeight = if (active) 14.sp else 13.sp,
                    maxLines = if (active) 3 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Lyrics placeholder pulse: alpha floor/ceiling, rise time and full period.
 * The period is 420 ms up + 760 ms down — deliberately asymmetric so the
 * three rows read as a wave travelling down the body rather than a blink.
 */
private const val SHIMMER_MIN_ALPHA = 0.10f
private const val SHIMMER_MAX_ALPHA = 0.26f
private const val SHIMMER_RISE_MS = 420
private const val SHIMMER_PERIOD_MS = 1180

@Composable
private fun LyricsLoading(bodyHeight: Dp) {
    val accent = LocalWearsicAccent.current
    Box(
        modifier = Modifier.fillMaxWidth().height(bodyHeight),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
        ) {
            // No spinner: just the shimmer rows (centered), promising the
            // lyric layout instead of an abstract loader.
            Spacer(modifier = Modifier.height(6.dp))
            // Shimmer placeholder rows: lyric-line-shaped bars breathing with
            // the app's shimmer language (staggered pulse). They promise the
            // layout the user is about to see instead of an abstract spinner
            // alone — the loading state stops reading as "frozen".
            // Driven by rememberInfiniteTransition, the same pattern as the
            // search placeholders: a manual animation coroutine here wrote
            // state every frame FOREVER, Compose never went idle, and
            // Espresso AppNotIdleException'd ScreenGalleryTest.lyrics_loading
            // in CI (infinite transitions themselves stay idle-safe — the M3
            // spinner passed this exact test in v1.9.45).
            // ONE transition drives all three rows (not one per row), and the
            // alpha is read in the DRAW phase — the pulse then invalidates a
            // draw, never a recomposition, so the loading state cannot cost a
            // frame of composition work per tick.
            val shimmer = rememberInfiniteTransition(label = "lyricsShimmer")
            // Battery gate (same rule as the loading shimmers in
            // WearsicComponents): when this composition is not RESUMED
            // (ambient/screen-off) the rows settle at full alpha via a snap
            // spec and the transition goes idle instead of requesting
            // frames nobody can see. While the wearer is looking at the
            // player the animation is bit-for-bit the original.
            val shimmerActive by rememberCompositionActive()
            val staticPulse = remember { mutableStateOf(SHIMMER_MAX_ALPHA) }
            val fractions = listOf(0.86f, 1f, 0.72f)
            val stagger = listOf(0, 170, 340)
            fractions.forEachIndexed { i, fraction ->
                val pulse = if (shimmerActive) {
                    shimmer.animateFloat(
                        initialValue = SHIMMER_MIN_ALPHA,
                        targetValue = SHIMMER_MAX_ALPHA,
                        // RepeatMode.Reverse reuses ONE tween in both directions,
                        // so it can only breathe symmetrically and it silently
                        // dropped the asymmetry this placeholder is built on:
                        // rise fast (420 ms), fall slowly (760 ms). Keyframes keeps
                        // that rhythm inside a single infinite animation (which,
                        // unlike a hand-rolled animate() loop, stays idle-safe).
                        animationSpec = infiniteRepeatable(
                            keyframes {
                                durationMillis = SHIMMER_PERIOD_MS
                                SHIMMER_MAX_ALPHA at SHIMMER_RISE_MS using FastOutSlowInEasing
                                SHIMMER_MIN_ALPHA at SHIMMER_PERIOD_MS
                            },
                            // Delay, not the default FastForward: FastForward would
                            // start each row ALREADY partway through the cycle, so
                            // the last row would lead and the wave would travel UP
                            // instead of down the body.
                            initialStartOffset = StartOffset(stagger[i], StartOffsetType.Delay),
                        ),
                        label = "lyricsShimmerPulse$i",
                    )
                } else {
                    staticPulse
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .fillMaxWidth(fraction)
                        .height(22.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .drawBehind {
                            drawRect(color = Color.White.copy(alpha = pulse.value))
                        },
                )
                if (i < fractions.lastIndex) Spacer(modifier = Modifier.height(14.dp))
            }
        }
    }
}

@Composable
private fun LyricsPlaceholder(
    message: String,
    isError: Boolean,
    onRetry: (() -> Unit)?,
    bodyHeight: Dp,
    isOffline: Boolean = false,
) {
    Box(
        modifier = Modifier.fillMaxWidth().height(bodyHeight),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = when {
                    isOffline -> Icons.Rounded.CloudOff
                    isError -> Icons.Rounded.Warning
                    else -> Icons.Rounded.MusicNote
                },
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.45f),
                modifier = Modifier.size(30.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = if (isOffline) "Offline" else message,
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
            if (isOffline) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Saved lyrics still work.",
                    color = Color.White.copy(alpha = 0.40f),
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
            }
            if (onRetry != null) {
                Spacer(modifier = Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.08f))
                        .wearsicClickable(onClick = onRetry)
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Retry",
                        color = LocalWearsicAccent.current,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
