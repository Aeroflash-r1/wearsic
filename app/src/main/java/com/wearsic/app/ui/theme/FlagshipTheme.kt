package com.wearsic.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Typography
import com.wearsic.app.R

/**
 * Wearsic "Violet Expressive" design system.
 *
 * This theme is applied to every screen EXCEPT the Now Playing screen, which
 * keeps its existing look. It is intentionally a separate theme (rather than
 * an edit of [WearsicTheme]) so the player can remain visually identical while
 * the rest of the app gets a complete redesign.
 *
 * Palette: pure black OLED with violet-tinted obsidian surfaces and a
 * Vibrant Violet → Indigo accent pair. Violet is the primary action colour,
 * indigo the secondary, lavender the highlight. Every colour stays vivid
 * against black and legible at 40 mm watch sizes.
 *
 * Token names are kept from the previous theme so every screen re-skins at
 * once; "Cyan" now carries the primary violet, "Orchid" the indigo, "Lime"
 * the lavender highlight.
 */
object FlagshipColors {
    // Canvas / surfaces (pure OLED black, violet-tinted depth)
    val Canvas = Color(0xFF000000)
    val SurfaceLow = Color(0xFF0B0812)
    val Surface = Color(0xFF120E1C)
    val SurfaceHigh = Color(0xFF1A1426)
    val SurfaceRaised = Color(0xFF241B33)
    val SurfaceGlow = Color(0xFF312346)

    // Signature violet accents
    val Cyan = Color(0xFF8B5CF6) // primary: vibrant violet
    val Orchid = Color(0xFF6366F1) // secondary: indigo
    val Lime = Color(0xFFC4B5FD) // highlight: lavender
    val Rose = Color(0xFFFF6B81)
    val Amber = Color(0xFFFFC46B)

    // Text
    val TextPrimary = Color(0xFFF4F1FF)
    val TextSecondary = Color(0xFFD6CFF0)
    val TextMuted = Color(0xFF8E86A8)
    val TextOnAccent = Color(0xFF140A24)

    // Glass
    val GlassFill = Color(0x14A78BFA)
    val GlassBorder = Color(0x33A78BFA)
    val Hairline = Color(0x1FA78BFA)

    // Semantic
    val Success = Color(0xFF7DE2A8)
    val Warning = Amber
    val Error = Rose

    /** The violet sweep used by hero cards and progress accents. */
    val Aurora = listOf(Cyan, Orchid, Lime)

    /** A calmer two-stop sweep for small pills and icon medallions. */
    val AuroraCool = listOf(Cyan, Orchid)

    /** Accent glow behind headers (radial gradients). */
    val GlowCyan = Color(0x338B5CF6)
    val GlowOrchid = Color(0x296366F1)
}

/**
 * Neutral "Google dark" palette: pure-black canvas, glossy grey raised
 * surfaces, white-grey hairlines. The accent and text tint still come from
 * Settings, so this is a surface treatment rather than a second theme.
 */
object FlagshipGreyColors {
    val Canvas = Color(0xFF000000)
    val SurfaceLow = Color(0xFF0C0C0E)
    val Surface = Color(0xFF161618)
    val SurfaceHigh = Color(0xFF1F1F22)
    val SurfaceRaised = Color(0xFF2A2A2E)

    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFFC7C7CC)
    val TextMuted = Color(0xFF8E8E93)
    val TextOnAccent = Color(0xFF101012)

    val GlassFill = Color(0x17FFFFFF)
    val GlassBorder = Color(0x2EFFFFFF)
    val Hairline = Color(0x1AFFFFFF)

    val Orchid = Color(0xFFC7C7CC)
    val Lime = Color(0xFFE5E5EA)
    val Amber = Color(0xFFD1D1D6)
    val Rose = Color(0xFFFF6B81)
    val Error = Color(0xFFFF6B81)
}

/** Display = Plus Jakarta Sans (geometric, flagship), body = Outfit (soft,
 * highly legible at watch sizes), mono = JetBrains Mono for timers/counters. */
val FlagshipDisplayFont = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans, FontWeight.Bold),
    Font(R.font.plus_jakarta_sans, FontWeight.ExtraBold),
)
val FlagshipBodyFont = FontFamily(
    Font(R.font.outfit, FontWeight.Normal),
    Font(R.font.outfit, FontWeight.Medium),
    Font(R.font.outfit, FontWeight.SemiBold),
    Font(R.font.outfit, FontWeight.Bold),
)
private val FlagshipMonoFont = FontFamily(
    Font(R.font.jetbrains_mono, FontWeight.Normal),
    Font(R.font.jetbrains_mono, FontWeight.Medium),
    Font(R.font.jetbrains_mono, FontWeight.Bold),
)

val FlagshipTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FlagshipDisplayFont,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 27.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.7).sp,
        textAlign = TextAlign.Center,
    ),
    displayMedium = TextStyle(
        fontFamily = FlagshipDisplayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 23.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.5).sp,
        textAlign = TextAlign.Center,
    ),
    titleLarge = TextStyle(
        fontFamily = FlagshipDisplayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FlagshipDisplayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FlagshipBodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FlagshipBodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 20.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FlagshipBodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FlagshipDisplayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FlagshipBodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.2.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FlagshipBodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.6.sp,
    ),
)

/** Build a cold-obsidian Material 3 scheme around the chosen accent colour.
 * Dynamic artwork tint still works: the accent drives primary/secondary. */
fun flagshipColorScheme(
    accent: Color,
    light: Boolean = false,
    grey: Boolean = false,
): ColorScheme {
    if (light) return lightFlagshipColorScheme(accent)
    if (grey) return greyFlagshipColorScheme(accent)
    return ColorScheme(
        primary = accent,
        primaryDim = lerp(accent, Color.White, 0.18f),
        primaryContainer = lerp(accent, Color.Black, 0.62f),
        onPrimary = FlagshipColors.TextOnAccent,
        onPrimaryContainer = lerp(accent, Color.White, 0.6f),
        secondary = FlagshipColors.Orchid,
        secondaryDim = lerp(FlagshipColors.Orchid, Color.Black, 0.35f),
        secondaryContainer = Color(0xFF2B1F4A),
        onSecondary = FlagshipColors.TextOnAccent,
        onSecondaryContainer = Color(0xFFE9DEFF),
        tertiary = FlagshipColors.Lime,
        onTertiary = Color(0xFF10240A),
        surfaceContainer = FlagshipColors.Surface,
        surfaceContainerLow = FlagshipColors.SurfaceLow,
        surfaceContainerHigh = FlagshipColors.SurfaceHigh,
        onSurface = FlagshipColors.TextPrimary,
        onSurfaceVariant = FlagshipColors.TextSecondary,
        outline = FlagshipColors.Hairline,
        outlineVariant = Color(0x0DFFFFFF),
        background = FlagshipColors.Canvas,
        onBackground = FlagshipColors.TextPrimary,
        error = FlagshipColors.Error,
        onError = FlagshipColors.TextOnAccent,
    )
}

/**
 * Neutral dark scheme for the Glossy Grey style: black canvas, grey
 * containers, white-grey outlines. The user accent still drives primary;
 * secondary/tertiary stay monochrome so the shell never gains a hue.
 */
private fun greyFlagshipColorScheme(accent: Color): ColorScheme = ColorScheme(
    primary = accent,
    primaryDim = lerp(accent, Color.White, 0.18f),
    primaryContainer = lerp(accent, Color.Black, 0.62f),
    onPrimary = FlagshipGreyColors.TextOnAccent,
    onPrimaryContainer = lerp(accent, Color.White, 0.6f),
    secondary = FlagshipGreyColors.TextSecondary,
    secondaryDim = FlagshipGreyColors.TextMuted,
    secondaryContainer = FlagshipGreyColors.SurfaceRaised,
    onSecondary = FlagshipGreyColors.TextOnAccent,
    onSecondaryContainer = FlagshipGreyColors.TextPrimary,
    tertiary = FlagshipGreyColors.Lime,
    onTertiary = FlagshipGreyColors.TextOnAccent,
    surfaceContainer = FlagshipGreyColors.Surface,
    surfaceContainerLow = FlagshipGreyColors.SurfaceLow,
    surfaceContainerHigh = FlagshipGreyColors.SurfaceHigh,
    onSurface = FlagshipGreyColors.TextPrimary,
    onSurfaceVariant = FlagshipGreyColors.TextSecondary,
    outline = FlagshipGreyColors.Hairline,
    outlineVariant = Color(0x12FFFFFF),
    background = FlagshipGreyColors.Canvas,
    onBackground = FlagshipGreyColors.TextPrimary,
    error = FlagshipGreyColors.Error,
    onError = FlagshipGreyColors.TextOnAccent,
)

/**
 * The white / light flagship palette: near-white surfaces, dark ink text and
 * slightly deepened accents for contrast. Same accent flow as the dark theme.
 */
object FlagshipLightColors {
    val Canvas = Color(0xFFF7F7FA)
    val SurfaceLow = Color(0xFFEDEDF2)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceHigh = Color(0xFFF1F1F6)
    val SurfaceRaised = Color(0xFFFFFFFF)
    val TextPrimary = Color(0xFF15171C)
    val TextSecondary = Color(0xFF4A4E58)
    val TextMuted = Color(0xFF7A7F8A)
    val TextOnAccent = Color(0xFFFFFFFF)
    val Hairline = Color(0x1F000000)
    val GlassFill = Color(0x0FFFFFFF)
    val GlassBorder = Color(0x33000000)
    val Orchid = Color(0xFF7C5CD6)
    val Lime = Color(0xFF5A8F2A)
    val Amber = Color(0xFF9A6A12)
    val Rose = Color(0xFFC04A68)
    val Error = Color(0xFFB3261E)
}

private fun lightFlagshipColorScheme(accent: Color): ColorScheme = ColorScheme(
    primary = accent,
    primaryDim = lerp(accent, Color.White, 0.22f),
    primaryContainer = lerp(accent, Color.White, 0.86f),
    onPrimary = Color(0xFFFFFFFF),
    onPrimaryContainer = FlagshipLightColors.TextPrimary,
    secondary = FlagshipLightColors.Orchid,
    secondaryDim = lerp(FlagshipLightColors.Orchid, Color.White, 0.35f),
    secondaryContainer = Color(0xFFE7DEF8),
    onSecondary = Color(0xFFFFFFFF),
    onSecondaryContainer = Color(0xFF2B1F4A),
    tertiary = FlagshipLightColors.Lime,
    onTertiary = Color(0xFFFFFFFF),
    surfaceContainer = FlagshipLightColors.Surface,
    surfaceContainerLow = FlagshipLightColors.SurfaceLow,
    surfaceContainerHigh = FlagshipLightColors.SurfaceHigh,
    onSurface = FlagshipLightColors.TextPrimary,
    onSurfaceVariant = FlagshipLightColors.TextSecondary,
    outline = FlagshipLightColors.Hairline,
    outlineVariant = Color(0x0D000000),
    background = FlagshipLightColors.Canvas,
    onBackground = FlagshipLightColors.TextPrimary,
    error = FlagshipLightColors.Error,
    onError = Color(0xFFFFFFFF),
)

/**
 * The surface/text palette a screen reads. Components take it from
 * [LocalFlagshipColors] so the same code renders the dark OR white palette
 * without a second set of components.
 */
data class FlagshipPalette(
    val canvas: Color,
    val surfaceLow: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val surfaceRaised: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val textOnAccent: Color,
    val hairline: Color,
    val glassFill: Color,
    val glassBorder: Color,
    val orchid: Color,
    val lime: Color,
    val amber: Color,
    val rose: Color,
    val error: Color,
)

private fun darkFlagshipPalette() = FlagshipPalette(
    canvas = FlagshipColors.Canvas,
    surfaceLow = FlagshipColors.SurfaceLow,
    surface = FlagshipColors.Surface,
    surfaceHigh = FlagshipColors.SurfaceHigh,
    surfaceRaised = FlagshipColors.SurfaceRaised,
    textPrimary = FlagshipColors.TextPrimary,
    textSecondary = FlagshipColors.TextSecondary,
    textMuted = FlagshipColors.TextMuted,
    textOnAccent = FlagshipColors.TextOnAccent,
    hairline = FlagshipColors.Hairline,
    glassFill = FlagshipColors.GlassFill,
    glassBorder = FlagshipColors.GlassBorder,
    orchid = FlagshipColors.Orchid,
    lime = FlagshipColors.Lime,
    amber = FlagshipColors.Amber,
    rose = FlagshipColors.Rose,
    error = FlagshipColors.Error,
)

private fun lightFlagshipPalette() = FlagshipPalette(
    canvas = FlagshipLightColors.Canvas,
    surfaceLow = FlagshipLightColors.SurfaceLow,
    surface = FlagshipLightColors.Surface,
    surfaceHigh = FlagshipLightColors.SurfaceHigh,
    surfaceRaised = FlagshipLightColors.SurfaceRaised,
    textPrimary = FlagshipLightColors.TextPrimary,
    textSecondary = FlagshipLightColors.TextSecondary,
    textMuted = FlagshipLightColors.TextMuted,
    textOnAccent = FlagshipLightColors.TextOnAccent,
    hairline = FlagshipLightColors.Hairline,
    glassFill = FlagshipLightColors.GlassFill,
    glassBorder = FlagshipLightColors.GlassBorder,
    orchid = FlagshipLightColors.Orchid,
    lime = FlagshipLightColors.Lime,
    amber = FlagshipLightColors.Amber,
    rose = FlagshipLightColors.Rose,
    error = FlagshipLightColors.Error,
)

private fun greyFlagshipPalette() = FlagshipPalette(
    canvas = FlagshipGreyColors.Canvas,
    surfaceLow = FlagshipGreyColors.SurfaceLow,
    surface = FlagshipGreyColors.Surface,
    surfaceHigh = FlagshipGreyColors.SurfaceHigh,
    surfaceRaised = FlagshipGreyColors.SurfaceRaised,
    textPrimary = FlagshipGreyColors.TextPrimary,
    textSecondary = FlagshipGreyColors.TextSecondary,
    textMuted = FlagshipGreyColors.TextMuted,
    textOnAccent = FlagshipGreyColors.TextOnAccent,
    hairline = FlagshipGreyColors.Hairline,
    glassFill = FlagshipGreyColors.GlassFill,
    glassBorder = FlagshipGreyColors.GlassBorder,
    orchid = FlagshipGreyColors.Orchid,
    lime = FlagshipGreyColors.Lime,
    amber = FlagshipGreyColors.Amber,
    rose = FlagshipGreyColors.Rose,
    error = FlagshipGreyColors.Error,
)

/**
 * Complete black & white: every surface is pure black (no grey or violet
 * tint in any card background), text/hairlines are white, accents forced
 * white by [FlagshipTheme]. Only the functional error red survives.
 */
private fun monoFlagshipPalette() = FlagshipPalette(
    canvas = Color.Black,
    surfaceLow = Color.Black,
    surface = Color.Black,
    surfaceHigh = Color.Black,
    surfaceRaised = Color.Black,
    textPrimary = Color.White,
    textSecondary = Color.White.copy(alpha = 0.78f),
    textMuted = Color.White.copy(alpha = 0.55f),
    textOnAccent = Color.Black,
    hairline = Color.White.copy(alpha = 0.22f),
    glassFill = Color.White.copy(alpha = 0.08f),
    glassBorder = Color.White.copy(alpha = 0.20f),
    orchid = Color.White,
    lime = Color.White,
    amber = Color.White,
    rose = Color.White,
    error = Color(0xFFFF6B7A),
)

/** Provided by [FlagshipTheme]; defaults to the dark palette. */
val LocalFlagshipColors = staticCompositionLocalOf { darkFlagshipPalette() }

/** App-wide default text tint when the user never picked one. */
val WearsicDefaultTextColor: Color = Color(0xFFB494FF) // Orchid

/**
 * Text-colour catalog offered in Settings. The first entry is the default
 * orchid; picking it stores null instead of an explicit colour.
 */
val WearsicTextColorChoices: List<Pair<String, Color>> = listOf(
    "Default" to WearsicDefaultTextColor,
    "White" to Color(0xFFFFFFFF),
    "Lavender" to Color(0xFFC4B5FD),
    "Mint" to Color(0xFF9BE7C4),
    "Sky" to Color(0xFF9CC7FF),
    "Peach" to Color(0xFFFFC9A8),
    "Rose" to Color(0xFFFF9EB5),
    "Lemon" to Color(0xFFF2E38A),
    "Sage" to Color(0xFFD6E38A),
)

/**
 * Apply the flagship look. Reads the app-wide [LocalWearsicAccent] so the
 * user's saved colour / dynamic artwork tint still flows through the redesign.
 * [light] selects the white palette from Settings.
 */
/**
 * Apply the flagship look. The shell is locked to Vibrant Violet + Indigo;
 * [textColor] (from Settings) re-tints the whole text hierarchy while the
 * accent stays violet. [light] selects the white palette from Settings.
 */
@Composable
fun FlagshipTheme(
    light: Boolean = false,
    /** Black canvas + glossy grey cards; overrides the violet obsidian shell. */
    grey: Boolean = false,
    /** Complete black & white (pure-black surfaces, white accent); wins over [grey]/[light]. */
    mono: Boolean = false,
    textColor: Color? = null,
    content: @Composable () -> Unit
) {
    // The shell follows the user's APP COLOUR (Navigation supplies it).
    // Artwork-driven accents stay a Now Playing feature, so a playing album
    // can never turn whole screens amber.
    val accent = LocalWearsicAccent.current
    val schemeAccent = if (mono) Color.White else accent
    val scheme = remember(accent, light, grey, mono) {
        flagshipColorScheme(schemeAccent, light = light, grey = grey)
    }
    val palette = remember(light, grey, mono, textColor) {
        val base = when {
            mono -> monoFlagshipPalette()
            light -> lightFlagshipPalette()
            grey -> greyFlagshipPalette()
            else -> darkFlagshipPalette()
        }
        // Mono with no explicit pick stays pure white text (not the orchid
        // default) — complete black & white means white text too.
        val tint = textColor ?: if (mono) Color.White else WearsicDefaultTextColor
        base.copy(
            textPrimary = tint,
            textSecondary = tint.copy(alpha = 0.78f),
            textMuted = tint.copy(alpha = 0.55f),
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalFlagshipColors provides palette,
        // Complete black & white also forces the accent white, overriding
        // the app-colour/dynamic pick for every surface in this tree.
        LocalWearsicAccent provides if (mono) Color.White else accent,
    ) {
        MaterialTheme(colorScheme = scheme, typography = FlagshipTypography) {
            content()
        }
    }
}
