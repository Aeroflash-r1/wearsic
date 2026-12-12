package com.wearsic.app.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Settings-driven liquid-glass toggle (on by default). When off, every
 * [liquidGlass] surface degrades to a plain hairline border and panels use
 * the opaque backdrop — the pre-liquid flat look, zero cost either way.
 */
val LocalLiquidGlassEnabled = staticCompositionLocalOf { true }

/**
 * Liquid-glass material for Wear OS, simulated the CPU-light way.
 *
 * Real backdrop blur (RenderEffect) is the expensive part of glass on a
 * watch GPU — it re-blurs every frame behind moving content and costs
 * smoothness. This material is draw-only instead: layered translucent
 * sheen gradients (vertical + diagonal reflection) and a hairline border.
 * Compose caches the gradients; nothing animates, so the glass itself
 * costs zero frame time. Motion still comes only from the existing
 * alpha/scale springs on the surfaces that use it.
 */
@Composable
fun Modifier.liquidGlass(
    shape: Shape,
    tint: Color = Color.White,
    borderAlpha: Float = 0.26f,
): Modifier {
    if (!LocalLiquidGlassEnabled.current) {
        // Flat fallback: just the hairline (callers supply their fill).
        return this.clip(shape).border(1.dp, tint.copy(alpha = borderAlpha), shape)
    }
    // Cached per tint: allocating fresh Brushes on every recomposition of
    // every glass surface was measurable GC churn on watch hardware.
    val verticalBrush = remember(tint) {
        Brush.verticalGradient(
            listOf(
                tint.copy(alpha = 0.26f),
                tint.copy(alpha = 0.10f),
                tint.copy(alpha = 0.03f),
            ),
        )
    }
    val diagonalBrush = remember(tint) {
        Brush.linearGradient(
            colors = listOf(
                Color.Transparent,
                tint.copy(alpha = 0.14f),
                Color.Transparent,
            ),
            start = Offset(0f, 0f),
            end = Offset.Infinite,
        )
    }
    return this
    .clip(shape)
    .background(verticalBrush)
    // Diagonal reflection streak, like light sliding across real glass.
    .background(diagonalBrush)
    .border(1.dp, tint.copy(alpha = borderAlpha), shape)
}

/**
 * Full-screen sub-page backdrop: translucent charcoal glass layered OVER
 * the existing UI — the list/artwork underneath stays faintly visible
 * through the tint (the liquid-sheet look), dissolving to near-black at
 * the bottom so foreground text keeps full contrast. Translucency does
 * the work a backdrop blur would, at zero per-frame cost.
 */
val LiquidGlassPanelBrush: Brush = Brush.verticalGradient(
    listOf(
        Color(0xFF17171F).copy(alpha = 0.80f),
        Color(0xFF0B0B10).copy(alpha = 0.90f),
        Color.Black.copy(alpha = 0.96f),
    ),
)

/** Opaque counterpart used when the liquid-glass setting is off. */
private val OpaquePanelBrush: Brush = Brush.verticalGradient(
    listOf(
        Color(0xFF14141B),
        Color(0xFF0B0B10),
        Color.Black,
    ),
)

/** Sub-page backdrop honoring the liquid-glass setting. */
@Composable
fun liquidPanelBrush(): Brush =
    if (LocalLiquidGlassEnabled.current) LiquidGlassPanelBrush else OpaquePanelBrush
