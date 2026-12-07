package com.wearsic.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.Refresh
import androidx.wear.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.wearsic.app.ui.components.WearsicGlassPanel
import com.wearsic.app.ui.components.WearsicScreenHeader
import com.wearsic.app.ui.components.WearsicSecondaryPillButton
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.WearsicAppBackground
import com.wearsic.app.ui.theme.WearsicError
import com.wearsic.app.ui.theme.rememberWearsicListContentPadding
import com.wearsic.app.ui.viewmodel.AccountViewModel
import com.wearsic.app.ui.util.wearsicEntrance
import com.wearsic.app.ui.util.wearsicRotaryScroll

/**
 * ACCOUNT — the watch face of the YouTube Music login.
 *
 * The cookie itself is pasted on the server's /setup page (a watch browser
 * is not the place for it); this screen shows the connection state, the
 * URL to open on the phone, and the account's music once connected.
 */
@Composable
fun AccountScreen(
    state: AccountViewModel.AccountUiState,
    onRefresh: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val accent = LocalWearsicAccent.current
    val status = state.status
    val connected = status?.connected == true
    val homeTracks = remember(state.homeTracks) { state.homeTracks.distinctBy { it.id } }

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier
            .fillMaxSize()
            .background(WearsicAppBackground)
    ) {
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .wearsicRotaryScroll(listState),
            contentPadding = rememberWearsicListContentPadding(it),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                WearsicScreenHeader(
                    title = "Account",
                    subtitle = "YouTube Music",
                    modifier = Modifier.wearsicEntrance(0)
                )
            }

            // ---- Connection card ----
            item {
                WearsicGlassPanel(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .wearsicEntrance(1),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val avatar = status?.accountThumbnail
                            if (connected && !avatar.isNullOrBlank()) {
                                coil.compose.AsyncImage(
                                    model = avatar,
                                    contentDescription = "Account picture",
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                connected -> accent
                                                status?.error != null -> WearsicError
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    connected -> status?.accountName ?: "Connected"
                                    status?.hasCookie == true -> "Login expired"
                                    else -> "Not connected"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (connected) {
                                "Liked songs and home picks are synced from your account."
                            } else {
                                "Open this on your phone, paste your YouTube Music cookie, then check again:"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!connected) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = state.setupUrl.ifBlank { "/setup" },
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = accent,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("account_setup_url"),
                            )
                        }
                        state.error?.takeIf { it.isNotBlank() }?.let { error ->
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = error,
                                style = MaterialTheme.typography.bodySmall,
                                color = WearsicError,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // ---- Actions ----
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    WearsicSecondaryPillButton(
                        label = if (state.loading) "Checking…" else "Check",
                        onClick = onRefresh,
                        icon = Icons.Rounded.Refresh,
                        modifier = Modifier.weight(1f).testTag("account_refresh")
                    )
                    if (connected) {
                        WearsicSecondaryPillButton(
                            label = "Sign out",
                            onClick = onSignOut,
                            icon = Icons.Rounded.Logout,
                            modifier = Modifier.weight(1f).testTag("account_sign_out")
                        )
                    }
                }
            }

        }
    }
}
