package com.wearsic.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicDimens
import com.wearsic.app.ui.theme.watchScaled
import com.wearsic.app.ui.theme.wearsicHeroCardBrush
import com.wearsic.app.ui.theme.wearsicSecondaryText
import com.wearsic.app.ui.util.wearsicClickable

/**
 * Album-style tile: large square artwork with the title underneath, meant to
 * sit two per row on the round face. The one card used by every "browse this
 * collection" surface (mixes, recommended playlists) so they read as one
 * design language instead of a grid here and plain rows there.
 */
@Composable
fun WearsicAlbumTile(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    artworkUrl: String? = null,
    testTag: String = "album_tile",
) {
    val artShape = RoundedCornerShape(watchScaled(WearsicDimens.ArtRadius))
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(watchScaled(WearsicDimens.CardRadius)))
            .wearsicClickable(onClick = onClick)
            .padding(watchScaled(3.dp))
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(artShape)
                // Missing artwork still looks intentional: the same aurora
                // gradient the hero cards use, with a quiet note glyph.
                .background(wearsicHeroCardBrush())
                .border(1.dp, LocalFlagshipColors.current.hairline, artShape),
        ) {
            if (!artworkUrl.isNullOrBlank()) {
                AsyncImage(
                    model = artworkUrl,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.MusicNote,
                    contentDescription = null,
                    tint = LocalWearsicAccent.current,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(watchScaled(26.dp)),
                )
            }
        }
        Spacer(Modifier.height(watchScaled(5.dp)))
        Text(
            text = title,
            color = LocalFlagshipColors.current.textPrimary,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                color = wearsicSecondaryText(),
                fontSize = 9.sp,
                lineHeight = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
