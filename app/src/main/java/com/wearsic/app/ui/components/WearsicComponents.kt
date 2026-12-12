package com.wearsic.app.ui.components
import com.wearsic.app.ui.theme.LocalFlagshipColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import coil.request.ImageRequest

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableStateOf
import com.wearsic.app.ui.util.rememberCompositionActive
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import com.wearsic.app.ui.theme.FlagshipColors
import com.wearsic.app.ui.theme.WearsicDisplayFont
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.theme.FlagshipBodyFont
import com.wearsic.app.ui.theme.FlagshipDisplayFont
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.watchScaled
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import com.wearsic.app.ui.components.FlagshipGlowHeader
import com.wearsic.app.ui.components.FlagshipSectionTitle
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.liquidGlass
import com.wearsic.app.ui.theme.WearsicMonoFont
import com.wearsic.app.ui.util.WearsicMotion
import com.wearsic.app.ui.util.wearsicClickable
/**
 * High-contrast vibrant primary pill button (e.g. "Downloads")
 * Styled with solid vibrant lavender #D0BCFF, dark icon container, and bold black text.
 */
@Composable
fun WearsicPrimaryPillButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = "primary_pill_button",
    subtitle: String? = null,
    badgeText: String? = null,
    backgroundColor: Color = LocalWearsicAccent.current,
    contentColor: Color = LocalFlagshipColors.current.textOnAccent,
    iconBgColor: Color = Color(0x1A000000)
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = if (pressed) WearsicMotion.Snappy else WearsicMotion.Bouncy,
        label = "primaryPillPress"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            // Minimum height (not fixed): the pill grows with font scale
            // instead of clipping larger accessibility text.
            .heightIn(min = 52.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(backgroundColor, backgroundColor.copy(alpha = 0.86f))))
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().testTag(testTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f, fill = false)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(iconBgColor),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = contentColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = label,
                        color = contentColor,
                        fontFamily = FlagshipDisplayFont,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            color = contentColor.copy(alpha = 0.7f),
                            fontFamily = FlagshipBodyFont,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (badgeText != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0x26000000))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badgeText,
                        color = contentColor,
                        fontFamily = FlagshipBodyFont,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/**
 * Compact elevated Midnight OLED tile for 2×2 navigation grids on round faces.
 * Places an accent-tinted icon medallion over a crisp label with a 48dp+ tap target.
 */
@Composable
fun WearsicActionTile(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = LocalWearsicAccent.current,
    badge: String? = null,
    testTag: String = "action_tile"
) {
    val cardShape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .heightIn(min = 74.dp)
            .clip(cardShape)
            .background(LocalFlagshipColors.current.surface)
            .border(1.dp, accentColor.copy(alpha = 0.28f), cardShape)
            .wearsicClickable(pressedScale = 0.95f, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 11.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // Material 3 filled-tonal icon: solid accent disc, white glyph.
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(accentColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = LocalFlagshipColors.current.textOnAccent,
                modifier = Modifier.size(19.dp)
            )
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = label,
            color = LocalFlagshipColors.current.textPrimary,
            fontFamily = FlagshipDisplayFont,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        if (badge != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = badge,
                color = accentColor,
                fontFamily = WearsicMonoFont,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

/**
 * Compact pill button for secondary actions (e.g. "Playlists", "Artists")
 * Styled with Midnight OLED layered surface, subtle border, vibrant accent icon, and crisp text.
 */
@Composable
fun WearsicSecondaryPillButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = "secondary_pill_button"
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = if (pressed) WearsicMotion.Snappy else WearsicMotion.Bouncy,
        label = "secondaryPillPress"
    )
    val cardShape = RoundedCornerShape(WearsicDimens.CardRadius)

    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(cardShape)
            .background(Brush.verticalGradient(listOf(LocalFlagshipColors.current.surfaceRaised, LocalFlagshipColors.current.surface)))
            // Liquid glass sheen + specular rim over the gradient fill.
            .liquidGlass(cardShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 14.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = LocalWearsicAccent.current,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                color = LocalFlagshipColors.current.textPrimary,
                fontFamily = FlagshipDisplayFont,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Settings pill button styled with #1C1B1F, border, white/60 icon, and white/80 tracking text.
 */
@Composable
fun WearsicSettingsActionPill(
    label: String = "Settings",
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = "settings_action_pill"
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = if (pressed) WearsicMotion.Snappy else WearsicMotion.Bouncy,
        label = "settingsPillPress"
    )

    Box(
        modifier = modifier
            .heightIn(min = WearsicDimens.TouchTarget)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(LocalFlagshipColors.current.surface)
            .border(1.dp, LocalFlagshipColors.current.hairline, CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 18.dp, vertical = 9.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = LocalFlagshipColors.current.textMuted,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label.uppercase(),
                color = LocalFlagshipColors.current.textSecondary,
                fontFamily = FlagshipDisplayFont,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp
            )
        }
    }
}

/**
 * Circular Icon Action Button. Visual size may be small, but the touchable
 * area is always at least 48dp (Wear OS touch-target guideline) and presses
 * give haptic feedback.
 */
@Composable
fun WearsicCircularIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 22.dp,
    backgroundColor: Color = LocalFlagshipColors.current.surface,
    iconTint: Color = LocalWearsicAccent.current,
    borderColor: Color = LocalFlagshipColors.current.hairline,
    testTag: String = "circular_icon_button"
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.86f else 1f,
        animationSpec = if (pressed) WearsicMotion.Snappy else WearsicMotion.Bouncy,
        label = "circularIconPress"
    )
    Box(
        modifier = modifier
            .size(if (size < 48.dp) 48.dp else size)
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                }
                .clip(CircleShape)
                .background(backgroundColor)
                .border(1.dp, borderColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = iconTint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * Frosted-glass surface: translucent fill, vertical sheen, hairline border.
 * The building block of the glassmorphism look.
 */
@Composable
fun WearsicGlassPanel(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .clip(shape)
            .background(LocalFlagshipColors.current.glassFill)
            // Liquid-glass sheen + specular rim over the frosted fill
            // (draw-only simulation — no backdrop blur, zero frame cost).
            .liquidGlass(shape),
        contentAlignment = Alignment.Center,
        content = content
    )
}

/**
 * Screen title header styled for round Wear OS displays.
 *
 * A small accent bar and generous type establish hierarchy. The bar uses
 * the app-wide accent (fixed lavender by default; the artwork accent when
 * Dynamic Accent is on) — one colour across every screen, never per-screen
 * colours. The surrounding canvas stays OLED black; decoration is local to
 * content. Icons are deliberately absent above the title.
 */
@Composable
fun WearsicScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    accentColor: Color? = null,
    showEyebrow: Boolean = false
) {
    FlagshipEnter {
        FlagshipGlowHeader(
            title = title,
            modifier = modifier,
            eyebrow = null,
            subtitle = subtitle,
            accentColor = accentColor ?: LocalWearsicAccent.current,
        )
    }
}

/**
 * Section subheading used inside lists (e.g. "Recently Played").
 *
 * Quiet by design: a small muted icon plus an uppercase, letter-spaced label
 * in secondary white — the way production music apps separate sections
 * without shouting. Optional trailing content (a count, a "See all", …).
 */
@Composable
fun WearsicSectionTitle(
    label: String,
    icon: ImageVector? = null,
    iconContentDescription: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    FlagshipSectionTitle(
        label = label,
        modifier = modifier,
        icon = icon,
        trailing = trailing,
    )
}

/**
 * Canonical empty state used by every list screen (Downloads, Queue,
 * Favorites, Playlists, playlist detail, Artists…). One implementation so
 * each screen's "nothing here yet" moment looks and reads identically:
 * a lavender icon medallion, a bold primary title and a muted hint line.
 */
@Composable
fun WearsicEmptyState(
    title: String,
    message: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    iconContentDescription: String? = null
) {
    FlagshipEnter {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(watchScaled(48.dp))
                .clip(RoundedCornerShape(WearsicDimens.ArtRadius))
                .background(LocalFlagshipColors.current.surfaceHigh)
                .border(1.dp, LocalFlagshipColors.current.glassBorder, RoundedCornerShape(WearsicDimens.ArtRadius)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = iconContentDescription,
                tint = LocalWearsicAccent.current,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = title,
            color = LocalFlagshipColors.current.textPrimary,
            fontFamily = FlagshipDisplayFont,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Text(
            text = message,
            color = LocalFlagshipColors.current.textMuted,
            fontFamily = FlagshipBodyFont,
            fontSize = 10.sp,
            lineHeight = 14.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
    }
    }
}

/**
 * A single-line, self-scrolling title.
 *
 * Long song names used to wrap onto a second line on the round face. That
 * pushed the artist line and transport down and clipped against the curved
 * edge, so a long title also cost layout stability. This keeps the text on
 * ONE line and slides it horizontally instead, so the FULL name is always
 * reachable while the composition never changes height.
 *
 * Uses Compose's [basicMarquee], so the loop is driven by the framework's
 * scroll machinery (and simply stops when the text is off-screen) rather
 * than by an animation this app has to keep alive. `initialDelayMillis` holds
 * the text still long enough for the screen's entrance motion to finish
 * first, so the two movements never compete.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WearsicMarqueeText(
    text: String,
    color: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Normal,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    startDelayMillis: Int = 900,
    gapDp: Int = 48,
    velocityDp: Int = 26
) {
    // Short texts never overflow a watch face — rendering them through
    // basicMarquee still keeps an infinite animation clock alive for as
    // long as the text is on screen (a real heat source on a 300mAh
    // battery). Gate it: static centered text unless it can actually
    // overflow (≈18+ chars on a 454px round face).
    val shouldMarquee = text.length > 18
    val textModifier = if (shouldMarquee) {
        // The marquee viewport is inset from the screen edges so the text
        // slides between bounds that never touch the bezel (the title used
        // to run all the way to the edges of the face).
        modifier
            .padding(horizontal = 10.dp)
            .basicMarquee(
                iterations = Int.MAX_VALUE,
                initialDelayMillis = startDelayMillis,
                spacing = MarqueeSpacing(gapDp.dp),
                velocity = velocityDp.dp
            )
    } else {
        modifier
    }
    Text(
        text = text,
        color = color,
        fontFamily = FlagshipDisplayFont,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontWeight = fontWeight,
        letterSpacing = letterSpacing,
        maxLines = 1,
        softWrap = false,
        textAlign = TextAlign.Center,
        modifier = textModifier
    )
}

/**
 * Canonical inline loading state (spinner + label) used by list screens
 * while their first page of content is being fetched.
 */
@Composable
fun WearsicLoadingState(
    label: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            color = wearsicSecondaryText(),
            fontFamily = FlagshipBodyFont,
            fontSize = 11.sp
        )
    }
}

/**
 * Settled shimmer values used while a placeholder's composition is not
 * RESUMED (ambient/screen-off/background): the sweep rests off-screen
 * (its target end) and the pulses rest at their bright end. They are
 * read in draw/layer phases exactly like the animated States they
 * replace, so the swap costs no recomposition and — because no
 * transition child is started — requests zero frames.
 */
private val StaticShimmerSweep = mutableStateOf(2f)
private val StaticShimmerPulse = mutableStateOf(0.75f)
private val StaticShimmerCompactPulse = mutableStateOf(0.7f)

/**
 * Expressive search loading: a shimmer placeholder shaped like a song row.
 *
 * Reads animation state strictly in draw (`drawBehind`) and layer (`graphicsLayer`)
 * phases so shimmer ticks cost zero composition or layout passes.
 */
@Composable
fun WearsicSearchShimmerRow(
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "searchShimmer")
    // Battery (no smoothness cost): while the composition is not RESUMED
    // (ambient/screen-off/background — nobody can see this placeholder) no
    // transition child is started at all: the sweep rests off-screen and
    // the pulse rests at its bright end via static states, so the infinite
    // transition requests zero frames. Interactive use is bit-for-bit the
    // original animation.
    val shimmerActive by rememberCompositionActive()
    val sweep = if (shimmerActive) {
        transition.animateFloat(
            initialValue = -1f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing), RepeatMode.Restart),
            label = "searchShimmerSweep"
        )
    } else {
        StaticShimmerSweep
    }
    val pulse = if (shimmerActive) {
        transition.animateFloat(
            initialValue = 0.4f,
            targetValue = 0.75f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "searchShimmerPulse"
        )
    } else {
        StaticShimmerPulse
    }
    val base = LocalFlagshipColors.current.surfaceHigh
    val highlightBrush = remember {
        Brush.horizontalGradient(
            listOf(Color.Transparent, Color.White.copy(alpha = 0.08f), Color.Transparent)
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(WearsicDimens.CardRadius))
            .drawBehind { drawRect(base.copy(alpha = pulse.value)) }
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(140.dp)
                .graphicsLayer { translationX = sweep.value * size.width * 1.4f }
                .background(highlightBrush)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(WearsicDimens.ArtRadius))
                    .background(base)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Box(
                    Modifier
                        .fillMaxWidth(0.72f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(base)
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .fillMaxWidth(0.45f)
                        .height(9.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(base)
                )
            }
        }
    }
}

/**
 * Album-shaped shimmer card — matches the AlbumCard layout (large centred
 * artwork, name line, uploader line). Driven in draw + layer phases only.
 */
@Composable
fun WearsicAlbumShimmerCard(
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "albumShimmer")
    // Same battery gate as the search shimmer: static states when not RESUMED.
    val shimmerActive by rememberCompositionActive()
    val sweep = if (shimmerActive) {
        transition.animateFloat(
            initialValue = -1f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing), RepeatMode.Restart),
            label = "albumShimmerSweep"
        )
    } else {
        StaticShimmerSweep
    }
    val pulse = if (shimmerActive) {
        transition.animateFloat(
            initialValue = 0.4f,
            targetValue = 0.75f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "albumShimmerPulse"
        )
    } else {
        StaticShimmerPulse
    }
    val base = LocalFlagshipColors.current.surfaceHigh
    val highlightBrush = remember {
        Brush.horizontalGradient(
            listOf(Color.Transparent, Color.White.copy(alpha = 0.08f), Color.Transparent)
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(WearsicDimens.CardRadius))
            .drawBehind { drawRect(base.copy(alpha = pulse.value)) },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().height(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(140.dp)
                    .graphicsLayer { translationX = sweep.value * size.width * 1.4f }
                    .background(highlightBrush)
            )
        }
        Box(
            modifier = Modifier
                .size(watchScaled(88.dp))
                .clip(RoundedCornerShape(WearsicDimens.ArtRadius))
                .background(base)
        )
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.6f)
                .height(13.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(base)
        )
        Spacer(Modifier.height(7.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.4f)
                .height(10.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(base)
        )
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Compact shimmer bar — pagination ("load more") state, running in draw + layer phases only.
 */
@Composable
fun WearsicCompactShimmer(
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "compactShimmer")
    // Same battery gate as the search shimmer: static states when not RESUMED.
    val shimmerActive by rememberCompositionActive()
    val sweep = if (shimmerActive) {
        transition.animateFloat(
            initialValue = -1f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
            label = "compactShimmerSweep"
        )
    } else {
        StaticShimmerSweep
    }
    val pulse = if (shimmerActive) {
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.7f,
            animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
            label = "compactShimmerPulse"
        )
    } else {
        StaticShimmerCompactPulse
    }
    val base = LocalFlagshipColors.current.surfaceHigh
    val highlightBrush = remember {
        Brush.horizontalGradient(
            listOf(Color.Transparent, Color.White.copy(alpha = 0.08f), Color.Transparent)
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .drawBehind { drawRect(base.copy(alpha = pulse.value)) }
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(120.dp)
                .graphicsLayer { translationX = sweep.value * size.width * 1.5f }
                .background(highlightBrush)
        )
    }
}


@Composable
fun NowPlayingMiniCard(
    title: String,
    artist: String,
    artworkUrl: String?,
    isPlaying: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val heroShape = RoundedCornerShape(WearsicDimens.CardRadius)
    val context = LocalContext.current
    val accent = LocalWearsicAccent.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .clip(heroShape)
            .background(LocalFlagshipColors.current.surfaceRaised)
            .border(1.dp, if (isPlaying) accent.copy(alpha = 0.45f) else LocalFlagshipColors.current.glassBorder, heroShape)
            .wearsicClickable(pressedScale = 0.97f, onClick = onClick)
            .testTag("now_playing_shortcut")
    ) {
        if (!artworkUrl.isNullOrBlank()) {
            val backdrop = remember(artworkUrl) {
                ImageRequest.Builder(context).data(artworkUrl).size(224).build()
            }
            AsyncImage(
                model = backdrop,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.86f), Color.Black.copy(alpha = 0.56f)))
            )
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                // Real album art (or the music-note chip when there is none).
                val artShape = RoundedCornerShape(WearsicDimens.ArtRadius)
                val artModifier = Modifier
                    .size(watchScaled(42.dp))
                    .clip(artShape)
                    .then(
                        if (isPlaying) Modifier.border(1.dp, Color.White.copy(alpha = 0.35f), artShape)
                        else Modifier.border(1.dp, LocalFlagshipColors.current.hairline, artShape)
                    )
                if (!artworkUrl.isNullOrBlank()) {
                    val artRequest = remember(artworkUrl) {
                        ImageRequest.Builder(context)
                            .data(artworkUrl)
                            .size(96)
                            .build()
                    }
                    AsyncImage(
                        model = artRequest,
                        contentDescription = "Now Playing",
                        contentScale = ContentScale.Crop,
                        modifier = artModifier
                    )
                } else {
                    Box(
                        modifier = artModifier.background(
                            if (isPlaying) Color.Black.copy(alpha = 0.25f) else LocalFlagshipColors.current.surfaceHigh
                        ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isPlaying) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(accent)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                        }
                        Text(
                            text = if (isPlaying) "NOW PLAYING" else "READY TO PLAY",
                            color = accent,
                            fontFamily = FlagshipDisplayFont,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            maxLines = 1
                        )
                    }
                    Spacer(modifier = Modifier.height(1.dp))
                    Text(
                        text = title,
                        color = LocalFlagshipColors.current.textPrimary,
                        fontFamily = FlagshipDisplayFont,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.2).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = artist,
                        color = Color.White.copy(alpha = 0.78f),
                        fontFamily = FlagshipBodyFont,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(
                        if (isPlaying) Color.White.copy(alpha = 0.9f) else LocalWearsicAccent.current
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (isPlaying) "Playing" else "Play",
                    tint = LocalFlagshipColors.current.textOnAccent,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

