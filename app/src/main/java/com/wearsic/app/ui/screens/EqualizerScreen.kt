package com.wearsic.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.wearsic.app.media.audio.EqualizerMode
import com.wearsic.app.ui.components.WearsicScreenHeader
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.WearsicDisplayFont
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.util.wearsicClickable
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll
import kotlin.math.log2

/**
 * Equalizer + loudness screen. Tuning lives in [EqualizerMode] (smooth
 * ISO curves interpolated onto the device's real EQ bands); this screen
 * is only the face: a live-morphing curve preview, the mode list with
 * per-mode sparklines, and the EBU R128 normalization toggle. Selected
 * mode applies everywhere immediately (service-side hardware EQ).
 */
@Composable
internal fun EqualizerScreen(
    mode: EqualizerMode,
    onModeSelected: (EqualizerMode) -> Unit,
    loudnessEnabled: Boolean,
    onLoudnessToggled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val accent = LocalWearsicAccent.current
    val colors = LocalFlagshipColors.current

    // Curve morph: displayed gains ease from the previous mode to the new
    // one so switching modes feels like the curve itself being retuned.
    var displayedGains by remember { mutableStateOf(mode.gainsDb) }
    LaunchedEffect(mode) {
        val from = displayedGains
        val to = mode.gainsDb
        val anim = Animatable(0f)
        anim.animateTo(1f, tween(durationMillis = 450, easing = FastOutSlowInEasing)) {
            displayedGains = from.mapIndexed { index, value -> value + (to[index] - value) * this.value }
        }
    }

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
                .testTag("equalizer_screen"),
            contentPadding = rememberWearsicListContentPadding(scaffoldPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                WearsicScreenHeader(
                    title = "Equalizer",
                    subtitle = mode.title,
                )
            }

            // ── Live curve preview ──────────────────────────────────────
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp)
                        .clip(RoundedCornerShape(WearsicDimens.CardRadius))
                        .background(colors.surface.copy(alpha = 0.55f))
                        .border(1.dp, colors.hairline, RoundedCornerShape(WearsicDimens.CardRadius))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("eq_curve_preview"),
                ) {
                    Column {
                        Canvas(modifier = Modifier.fillMaxWidth().height(84.dp)) {
                            drawCurve(
                                gainsDb = displayedGains,
                                accent = accent,
                                zeroLineColor = Color.White.copy(alpha = 0.18f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            listOf("31", "125", "500", "2k", "8k", "16k").forEach { label ->
                                Text(
                                    text = label,
                                    color = wearsicSecondaryText(),
                                    fontFamily = WearsicDisplayFont,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            // ── Loudness normalization (EBU R128) ───────────────────────
            item {
                LoudnessToggleRow(
                    enabled = loudnessEnabled,
                    onToggled = onLoudnessToggled,
                )
            }

            // ── Modes ───────────────────────────────────────────────────
            item {
                Text(
                    text = "SOUND MODES",
                    color = accent,
                    fontFamily = WearsicDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(
                count = EqualizerMode.entries.size,
                key = { index -> EqualizerMode.entries[index].name },
            ) { index ->
                val candidate = EqualizerMode.entries[index]
                EqModeRow(
                    candidate = candidate,
                    selected = candidate == mode,
                    onClick = { onModeSelected(candidate) },
                )
            }

            item {
                Text(
                    text = "Applied live · even with the screen off",
                    color = wearsicSecondaryText(),
                    fontFamily = WearsicDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun LoudnessToggleRow(
    enabled: Boolean,
    onToggled: (Boolean) -> Unit,
) {
    val accent = LocalWearsicAccent.current
    val colors = LocalFlagshipColors.current
    val shape = RoundedCornerShape(WearsicDimens.CardRadius)
    val knobOffset by animateDpAsState(
        targetValue = if (enabled) 16.dp else 0.dp,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "eqLoudnessKnob",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(shape)
            .background(if (enabled) colors.surface.copy(alpha = 0.45f) else colors.surfaceRaised)
            .border(
                1.dp,
                if (enabled) accent.copy(alpha = 0.5f) else colors.hairline,
                shape,
            )
            .wearsicClickable(onClick = { onToggled(!enabled) })
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("eq_loudness_toggle"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(if (enabled) accent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.07f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                contentDescription = null,
                tint = if (enabled) accent else colors.textMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Normalize loudness",
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "−14 LUFS · every song matched",
                color = wearsicSecondaryText(),
                fontFamily = WearsicDisplayFont,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Switch: track + sliding knob.
        Box(
            modifier = Modifier
                .width(36.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(50))
                .background(if (enabled) accent else Color.White.copy(alpha = 0.14f))
                .padding(3.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .padding(start = knobOffset)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(if (enabled) Color.Black else Color.White.copy(alpha = 0.75f)),
            )
        }
    }
}

@Composable
private fun EqModeRow(
    candidate: EqualizerMode,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val accent = LocalWearsicAccent.current
    val colors = LocalFlagshipColors.current
    val shape = RoundedCornerShape(WearsicDimens.CardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(shape)
            .background(if (selected) colors.surfaceHigh.copy(alpha = 0.45f) else colors.surfaceRaised)
            .border(
                1.dp,
                if (selected) accent.copy(alpha = 0.5f) else colors.hairline,
                shape,
            )
            .wearsicClickable(pressedScale = 0.98f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("eq_mode_${candidate.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Radio: ring + filled core when selected.
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .border(1.5.dp, if (selected) accent else colors.textMuted, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(accent),
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = candidate.title,
                color = colors.textPrimary,
                fontFamily = WearsicDisplayFont,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = candidate.subtitle,
                color = wearsicSecondaryText(),
                fontFamily = WearsicDisplayFont,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Canvas(modifier = Modifier.width(58.dp).height(22.dp)) {
            drawCurve(
                gainsDb = candidate.gainsDb,
                accent = if (selected) accent else Color.White.copy(alpha = 0.35f),
                zeroLineColor = Color.Transparent,
                fill = false,
            )
        }
    }
}

/**
 * Smooth curve through log-spaced control points (±8 dB window), with an
 * optional soft fill under the line and a faint zero axis.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCurve(
    gainsDb: List<Float>,
    accent: Color,
    zeroLineColor: Color,
    fill: Boolean = true,
) {
    val freqs = EqualizerMode.CONTROL_FREQUENCIES_HZ
    val minLog = log2(freqs.first().toDouble())
    val maxLog = log2(freqs.last().toDouble())
    val midY = size.height / 2f
    val amp = size.height / 2f - 4.dp.toPx()
    val points = gainsDb.mapIndexed { index, gain ->
        val x = ((log2(freqs[index].toDouble()) - minLog) / (maxLog - minLog)).toFloat() * size.width
        val y = midY - (gain.coerceIn(-8f, 8f) / 8f) * amp
        Offset(x, y)
    }
    if (zeroLineColor != Color.Transparent) {
        drawLine(zeroLineColor, Offset(0f, midY), Offset(size.width, midY), strokeWidth = 1.dp.toPx())
    }
    if (points.size < 2) return
    val path = Path()
    path.moveTo(points.first().x, points.first().y)
    for (i in 1 until points.size) {
        val prev = points[i - 1]
        val curr = points[i]
        val midX = (prev.x + curr.x) / 2f
        val midYPoint = (prev.y + curr.y) / 2f
        path.quadraticBezierTo(prev.x, prev.y, midX, midYPoint)
    }
    path.lineTo(points.last().x, points.last().y)
    if (fill) {
        val fillPath = Path().apply {
            addPath(path)
            lineTo(points.last().x, midY)
            lineTo(points.first().x, midY)
            close()
        }
        drawPath(fillPath, color = accent.copy(alpha = 0.22f), style = Fill)
    }
    drawPath(
        path,
        color = accent,
        style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    // Control-point dots on the hero curve only (fill mode).
    if (fill) {
        points.forEach { point ->
            drawCircle(color = accent, radius = 2.dp.toPx(), center = point)
        }
    }
}
