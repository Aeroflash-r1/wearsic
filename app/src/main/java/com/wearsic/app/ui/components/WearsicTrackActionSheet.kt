package com.wearsic.app.ui.components
import com.wearsic.app.ui.theme.liquidPanelBrush
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.FlagshipDisplayFont
import com.wearsic.app.ui.theme.FlagshipBodyFont
import com.wearsic.app.ui.theme.liquidGlass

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.util.wearsicEntrance
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import com.wearsic.app.model.Playlist
import com.wearsic.app.model.Track
import com.wearsic.app.ui.theme.WearsicBodyFont
import com.wearsic.app.ui.util.wearsicClickable

/**
 * Long-press action sheet for any track row (glassmorphism overlay):
 *   ▶ Play now · ＋ Queue · ＋ To Playlist ▸ · ⬇ Download · 🗑 Remove? · ✕
 * Playlist mode lists server playlists plus "New playlist" (inline name input).
 * [onRemove] is optional — pass it (e.g. from favorites/playlist detail) to
 * surface the destructive action here instead of as an inline row button.
 */
@Composable
fun WearsicTrackActionSheet(
    track: Track,
    playlists: List<Playlist>,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onQueue: () -> Unit,
    onDownload: () -> Unit,
    onAddToPlaylist: (String) -> Unit,
    onCreatePlaylistAndAdd: (String) -> Unit,
    onRemove: (() -> Unit)? = null,
    removeLabel: String = "Remove",
    onToggleFavorite: (() -> Unit)? = null,
    isFavorite: Boolean = false,
    modifier: Modifier = Modifier
) {
    var mode by remember { mutableStateOf("menu") } // menu | pick | create
    var newName by remember { mutableStateOf("") }
    // One scroll state for the body, RESET on every mode switch: sharing
    // the offset across modes pushed pick/create's first row half-off the
    // top of the viewport whenever the menu had been scrolled.
    val sheetScroll = rememberScrollState()
    LaunchedEffect(mode) { sheetScroll.scrollTo(0) }

    // FULL-SCREEN Wear OS page: no floating card. The whole face is the
    // screen, with a proper header, scrollable rows and a round-safe column
    // (see WearsicRoundColumn) so nothing is ever sliced by the bezel.
    WearsicRoundColumn(
        modifier = modifier
            .fillMaxSize()
            .background(liquidPanelBrush())
            .testTag("track_action_sheet")
            .wearsicEntrance(riseDp = 8f)
    ) {
        // Header row: title + optional subtitle + close.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = LocalWearsicAccent.current,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    color = wearsicSecondaryText(),
                    fontFamily = FlagshipBodyFont,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .wearsicClickable(pressedScale = 0.86f, onClick = onDismiss),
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

        // Body: scrollable, one full-width action per row, centred when it
        // is shorter than the viewport.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // Clip scroll overflow to the body viewport (same fix as
                // WearsicDialogPanel: rows must never draw over the header).
                .clipToBounds(),
        ) {
            // Top-aligned scroll body (see WearsicDialogPanel): first row
            // always fully visible, tall sheets scroll — never clipped.
            val viewportHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(sheetScroll)
                    .heightIn(min = viewportHeight)
                    .padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                // Centre wrap-content children (the 70% divider) on the
                // sheet's centreline; full-width rows are unaffected.
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {

            when (mode) {
                "menu" -> {
                    SheetAction(Icons.Rounded.PlayArrow, "Play now") { onDismiss(); onPlay() }
                    SheetAction(Icons.AutoMirrored.Rounded.QueueMusic, "Queue next") { onDismiss(); onQueue() }
                    SheetAction(Icons.Rounded.Add, "To playlist") { mode = "pick" }
                    SheetAction(Icons.Rounded.Download, "Download") { onDismiss(); onDownload() }
                    if (onToggleFavorite != null) {
                        SheetAction(
                            if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            // Short toggle labels (match the player Actions
                            // wording): "Remove favorite" truncated in-row.
                            if (isFavorite) "Favorited" else "Favorite"
                        ) { onDismiss(); onToggleFavorite() }
                    }
                    if (onRemove != null) {
                        SheetAction(Icons.Rounded.Delete, removeLabel) { onDismiss(); onRemove() }
                    }
                }
                "pick" -> {
                    playlists.forEach { playlist ->
                        SheetAction(Icons.AutoMirrored.Rounded.QueueMusic, playlist.name) {
                            onDismiss()
                            onAddToPlaylist(playlist.id)
                        }
                    }
                    SheetAction(Icons.Rounded.Add, "New playlist") { mode = "create" }
                    Spacer(modifier = Modifier.size(4.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.7f)
                            .height(1.dp)
                            .background(LocalFlagshipColors.current.glassBorder)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    SheetAction(Icons.Rounded.Close, "Back") { mode = "menu" }
                }
                else -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.35f))
                            .border(1.dp, LocalWearsicAccent.current, CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = newName,
                            onValueChange = { newName = it },
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = LocalFlagshipColors.current.textPrimary,
                                fontFamily = FlagshipBodyFont,
                                fontSize = 12.sp
                            ),
                            cursorBrush = SolidColor(LocalWearsicAccent.current),
                            // Placeholder, matching the Playlists create field —
                            // an empty field used to render as a blank pill.
                            decorationBox = { innerTextField ->
                                if (newName.isEmpty()) {
                                    Text(
                                        "Playlist name...",
                                        color = LocalFlagshipColors.current.textMuted,
                                        fontFamily = FlagshipBodyFont,
                                        fontSize = 12.sp,
                                    )
                                }
                                innerTextField()
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    val n = newName.trim()
                                    if (n.isNotBlank()) {
                                        onDismiss()
                                        onCreatePlaylistAndAdd(n)
                                    }
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(modifier = Modifier.size(6.dp))
                    SheetAction(Icons.Rounded.Add, "Create & add") {
                        val n = newName.trim()
                        if (n.isNotBlank()) {
                            onDismiss()
                            onCreatePlaylistAndAdd(n)
                        }
                    }
                    SheetAction(Icons.Rounded.Close, "Back") { mode = "pick" }
                }
            }
        }
    }
    }
}

@Composable
private fun SheetAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Comfortable one-finger touch height on the 44mm display; grows
            // with font scale instead of clipping larger text.
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(18.dp))
            .wearsicClickable(pressedScale = 0.97f, onClick = onClick)
            .background(LocalFlagshipColors.current.surface.copy(alpha = 0.66f))
            // Liquid glass over the translucent surface: sheen + specular rim.
            .liquidGlass(RoundedCornerShape(18.dp))
            .padding(horizontal = 9.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(LocalWearsicAccent.current.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = LocalWearsicAccent.current,
                modifier = Modifier.size(14.dp)
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            color = LocalFlagshipColors.current.textPrimary,
            fontFamily = FlagshipBodyFont,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

