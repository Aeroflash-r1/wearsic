package com.wearsic.app.ui.screens
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.WearsicTextColorChoices
import com.wearsic.app.ui.theme.liquidGlass
import com.wearsic.app.ui.theme.FlagshipColors
import com.wearsic.app.ui.theme.FlagshipDisplayFont
import com.wearsic.app.ui.theme.FlagshipBodyFont

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.tooling.preview.devices.WearDevices
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.wearsic.app.BuildConfig
import com.wearsic.app.model.WearsicError
import com.wearsic.app.network.model.ConnectionTestState
import com.wearsic.app.update.AppUpdateState
import com.wearsic.app.util.Validation
import kotlinx.coroutines.delay
import com.wearsic.app.ui.components.WearsicScreenHeader
import com.wearsic.app.ui.components.WearsicSecondaryPillButton
import androidx.compose.foundation.shape.RoundedCornerShape
import com.wearsic.app.ui.theme.WearsicBodyFont
import com.wearsic.app.ui.theme.WearsicDisplayFont
import com.wearsic.app.ui.theme.WearsicMonoFont
import com.wearsic.app.ui.theme.WearsicSurfaceRaised
import com.wearsic.app.ui.theme.watchScaled
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.theme.wearsicAccentContainer
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppColorChoices
import com.wearsic.app.ui.theme.WearsicDefaultAccent
import com.wearsic.app.ui.theme.WearsicDefaultTextColor
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.theme.WearsicError
import com.wearsic.app.ui.theme.WearsicGlassBorder
import com.wearsic.app.ui.theme.WearsicGlassFill
import com.wearsic.app.ui.theme.WearsicSuccess
import com.wearsic.app.ui.theme.WearsicSurface
import com.wearsic.app.ui.theme.WearsicSurfaceActive
import com.wearsic.app.ui.theme.WearsicSurfaceBorderSubtle
import com.wearsic.app.ui.theme.WearsicTextMuted
import com.wearsic.app.ui.theme.WearsicTextPrimary
import com.wearsic.app.ui.theme.WearsicTextPrimaryDark
import com.wearsic.app.ui.theme.WearsicTheme

import com.wearsic.app.ui.util.wearsicClickable
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll

// Extracted from SettingsScreen.kt: the standalone Settings sub-composables
// (server-profile row, pill item, guarded text-field state, color swatch).
// Visibility widened private -> internal for the move; behavior unchanged.

/**
 * One saved server profile row in the original pill language. The wide
 * left/centre area applies the profile on tap; the trailing icon deletes it
 * (deletion asks for confirmation). The active profile is highlighted.
 */
@Composable
internal fun ServerProfileRow(
    profile: com.wearsic.app.data.ServerProfile,
    isActive: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val shape = RoundedCornerShape(WearsicDimens.CardRadius)
    Box(
        modifier = Modifier
            // Inset BEFORE fillMaxWidth so the card's rounded ends stay inside
            // the round bezel chord instead of being clipped by it.
            .padding(horizontal = watchScaled(6.dp))
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (isActive) LocalFlagshipColors.current.surfaceHigh.copy(alpha = 0.45f)
                else LocalFlagshipColors.current.surfaceRaised
            )
            .border(
                1.dp,
                if (isActive) LocalWearsicAccent.current.copy(alpha = 0.5f)
                else LocalFlagshipColors.current.hairline,
                shape
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("settings_profile_${profile.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = WearsicDimens.TouchTarget)
                    .clip(shape)
                    .wearsicClickable(pressedScale = 0.98f, onClick = onClick)
                    .padding(end = 6.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        color = LocalFlagshipColors.current.textPrimary,
                        fontFamily = FlagshipDisplayFont,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = profile.url,
                        color = wearsicSecondaryText(),
                        fontFamily = WearsicMonoFont,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = if (isActive) {
                        Icons.Rounded.CheckCircle
                    } else {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    },
                    contentDescription = if (isActive) "Active profile" else "Switch to this profile",
                    tint = if (isActive) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    modifier = Modifier.size(if (isActive) 16.dp else 18.dp)
                )
            }
            Icon(
                imageVector = Icons.Rounded.Delete,
                contentDescription = "Delete profile",
                tint = WearsicError,
                modifier = Modifier
                    .size(WearsicDimens.TouchTarget)
                    .clip(CircleShape)
                    .clickable { onDelete() }
                    .padding(12.dp)
            )
        }
    }
}

@Composable
internal fun SettingsPillItem(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: androidx.compose.ui.graphics.Color = LocalWearsicAccent.current,
    showChevron: Boolean = false,
    subtitleMaxLines: Int = 1,
    /** Real profile picture shown instead of the icon medallion. */
    avatarUrl: String? = null,
    testTag: String = "settings_pill"
) {
    val cardShape = RoundedCornerShape(WearsicDimens.CardRadius)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = WearsicDimens.TouchTarget)
            .clip(cardShape)
            .background(LocalFlagshipColors.current.surfaceHigh)
            // Liquid sheen + specular rim (plain hairline when the
            // liquid-glass setting is off).
            .liquidGlass(cardShape)
            .wearsicClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Material 3 filled-tonal icon container (or the real avatar).
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(iconTint.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center
            ) {
                if (!avatarUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = avatarUrl,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                    )
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = iconTint,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = LocalFlagshipColors.current.textPrimary,
                    fontFamily = FlagshipDisplayFont,
                    // 12sp (was 13): long titles ("Clear Downloads",
                    // "Spatial turns") ellipsized mid-word beside the icon.
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    color = wearsicSecondaryText(),
                    fontFamily = FlagshipBodyFont,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (showChevron) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = LocalFlagshipColors.current.textMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * Text-editing state for a field whose canonical value lives in an async
 * store (DataStore). While the field is focused its local text is the source
 * of truth; inbound values are adopted only when they cannot be a stale echo
 * racing a save we just issued. This is what makes typing an address on the
 * watch keyboard stop "backspacing itself".
 */
// Internal: SettingsScreen's body holds these states (its fields' types).
internal class GuardedTextFieldState(initial: String) {
    var text by mutableStateOf(initial)
    var focused by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    /** The value we expect the store to emit after a save; consumed once. */
    var pendingCommit by mutableStateOf<String?>(null)
}

/**
 * Whether an inbound store value may replace the editor text: only while
 * unfocused, and only when no save of ours is still in flight (or this
 * emission IS that save landing). Pure/callable from tests.
 */
internal fun guardedFieldShouldAdopt(pendingCommit: String?, external: String, focused: Boolean): Boolean =
    !focused && (pendingCommit == null || external == pendingCommit)

@Composable
internal fun rememberGuardedTextFieldState(external: String): GuardedTextFieldState {
    val state = remember { GuardedTextFieldState(external) }

    // pendingCommit is a key: when the safety valve below clears a stuck
    // pending value, this effect re-runs and can finally adopt the store
    // value instead of leaving the field frozen on the old text.
    LaunchedEffect(external, state.focused, state.pendingCommit) {
        if (guardedFieldShouldAdopt(state.pendingCommit, external, state.focused)) {
            if (state.pendingCommit != null) state.pendingCommit = null
            if (state.text != external) state.text = external
        }
    }

    // Safety valve: a save that never round-trips (screen left before the
    // write landed, storage hiccup) must not block sync forever.
    LaunchedEffect(state.pendingCommit) {
        if (state.pendingCommit != null) {
            delay(2500)
            state.pendingCommit = null
        }
    }

    return state
}

/**
 * A single colour swatch in the App Colour catalog. Selected swatches get a
 * white ring; the current accent fills the dot.
 */
@Composable
internal fun AppColorSwatch(
    name: String,
    color: Color,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .wearsicClickable(onClick = onClick)
            .padding(vertical = 4.dp)
            .testTag(testTag)
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(color)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) LocalWearsicAccent.current else LocalFlagshipColors.current.glassBorder,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    // Contrast against the swatch itself, not the text colour
                    // (a text-coloured check vanishes on its own swatch).
                    tint = if (color.luminance() > 0.5f) Color.Black else Color.White,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = name,
            color = if (selected) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
            fontFamily = FlagshipBodyFont,
            fontSize = 8.sp,
            maxLines = 1
        )
    }
}
