package com.wearsic.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import com.wearsic.app.ui.theme.liquidPanelBrush
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.liquidGlass
import com.wearsic.app.ui.theme.WearsicError
import com.wearsic.app.ui.util.wearsicClickable
import com.wearsic.app.ui.util.wearsicEntrance

/**
 * The safe drawing column for a round Wear face.
 *
 * A centred column of 68% of the display's short side, inset 34 dp from the
 * top and bottom, is guaranteed to sit inside the circle: at those extremes
 * the chord of the round face is still wider than the column. That means a
 * full-screen sub-page can use normal full-width rows and never get sliced
 * by the bezel, no matter how its body scrolls.
 *
 * This replaces the old per-row "chord" maths, which measured its own height
 * as if it were the display and therefore left the header/edges unprotected.
 */
@Composable
fun WearsicRoundColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val side = if (maxWidth < maxHeight) maxWidth else maxHeight
        val safeWidth = side * 0.68f
        Column(
            modifier = Modifier
                .width(safeWidth)
                .fillMaxHeight()
                // 30dp (was 34): still inside the chord at header/footer
                // glyph heights on every face size, and reclaims 8dp of
                // body height so dialog content fits without spilling.
                .padding(vertical = 30.dp),
            // Centered by default: wrap-content children (single footer
            // buttons, dividers) sit on the column's centreline instead of
            // hugging the left edge — the misalignment that made every
            // dialog/sheet sub-page look disjointed. Full-width children
            // (headers, rows, fields) are unaffected.
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/**
 * A full-screen Wear OS sub-page (create / rename / delete / confirm).
 *
 * Header with a close target, a vertically-centred scrollable body, and an
 * optional fixed footer for the primary action. Everything lives inside
 * [WearsicRoundColumn], so the round bezel can never cut a corner off.
 */
@Composable
fun WearsicDialogPanel(
    onDismiss: () -> Unit,
    title: String,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    WearsicRoundColumn(
        modifier = Modifier
            .fillMaxSize()
            // Liquid-glass backdrop: charcoal sheen dissolving to black
            // (draw-only gradient, no backdrop blur — see LiquidGlass.kt).
            .background(liquidPanelBrush())
            .wearsicEntrance(riseDp = 8f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = LocalFlagshipColors.current.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .wearsicClickable(pressedScale = 0.86f, onClick = onDismiss)
                    .testTag("dialog_close"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = LocalFlagshipColors.current.textPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(2.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(LocalFlagshipColors.current.glassBorder)
        )

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // HARD clip to the body viewport: tall content scrolls
                // inside the body instead of drawing over the header/footer
                // (the create-dialog field used to spill onto its button).
                .clipToBounds(),
        ) {
            // Top-aligned scroll body: the first row is ALWAYS fully
            // visible at scroll 0 and tall content scrolls up into view.
            // (Centred arrangements in a scroll column clip tall content's
            // top half-off and make it unreachable — verified on-device.)
            val viewportHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = viewportHeight)
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.Top,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                content()
            }
        }

        if (footer != null) {
            Spacer(modifier = Modifier.height(6.dp))
            // Full-width, centred footer slot: single primary buttons centre
            // instead of hugging the left edge; multi-button rows already
            // fill the width and pass through unchanged.
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                footer()
            }
        }
    }
}

/**
 * The one pill button used by every sub-page footer, so Create / Delete /
 * Cancel are always the same size and shape.
 */
@Composable
fun WearsicDialogButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = LocalFlagshipColors.current
    val accent = LocalWearsicAccent.current
    val background = when {
        destructive -> WearsicError.copy(alpha = 0.24f)
        filled -> accent.copy(alpha = if (enabled) 1f else 0.35f)
        else -> colors.glassFill
    }
    val glassTint = when {
        destructive -> WearsicError
        else -> Color.White
    }
    val glassBorderAlpha = when {
        destructive -> 0.55f
        filled -> 0.25f
        else -> 0.20f
    }
    val textColor = when {
        destructive -> WearsicError
        filled -> colors.textOnAccent
        else -> colors.textPrimary
    }
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .background(background)
            // Liquid sheen + specular rim over the fill (draw-only; the
            // press spring above remains the only motion).
            .liquidGlass(CircleShape, tint = glassTint, borderAlpha = glassBorderAlpha)
            .wearsicClickable(enabled = enabled, pressedScale = 0.94f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (enabled) textColor else textColor.copy(alpha = 0.5f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
