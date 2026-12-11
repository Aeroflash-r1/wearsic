package com.wearsic.app.ui.screens
import com.wearsic.app.ui.theme.LocalFlagshipColors
import com.wearsic.app.ui.theme.WearsicTextColorChoices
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
import androidx.compose.material.icons.rounded.DarkMode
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

@Composable
fun SettingsScreen(
    serverUrl: String = "",
    connectionTestState: ConnectionTestState = ConnectionTestState.Idle,
    onServerUrlChanged: (String) -> Unit = {},
    onTestConnection: (String) -> Unit = {},
    apiKey: String = "",
    onApiKeyChanged: (String) -> Unit = {},
    onOpenStorage: () -> Unit = {},
    onOpenServerDashboard: () -> Unit = {},
    dynamicColorEnabled: Boolean = false,
    onDynamicColorToggled: (Boolean) -> Unit = {},
    /** "dark" or "light" flagship palette. */

    userAccentArgb: Int? = null,
    onUserAccentSelected: (Int) -> Unit = {},
    /** User-picked text colour (ARGB) or null for the default off-white. */
    textColorArgb: Int? = null,
    onTextColorSelected: (Int?) -> Unit = {},
    /** Bezel/crown scroll direction (Settings > Bezel Scroll). */
    rotaryDirectionInverted: Boolean = false,
    onRotaryDirectionToggled: (Boolean) -> Unit = {},
    /** When lyrics are cached on the watch (Settings > Lyrics Downloads). */
    lyricsDownloadMode: Int = com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_OFF,
    onLyricsDownloadModeChanged: (Int) -> Unit = {},
    searchSuggestionsEnabled: Boolean = true,
    onSearchSuggestionsToggled: (Boolean) -> Unit = {},
    profiles: List<com.wearsic.app.data.ServerProfile> = emptyList(),
    onSaveProfile: (String) -> Unit = {},
    onApplyProfile: (com.wearsic.app.data.ServerProfile) -> Unit = {},
    onRemoveProfile: (String) -> Unit = {},
    autoCacheEnabled: Boolean = true,
    onAutoCacheToggled: (Boolean) -> Unit = {},
    offlineLimitSongs: Int = 15,
    onOfflineLimitChanged: (Int) -> Unit = {},
    onClearDownloads: () -> Unit = {},
    /** Watch-app self-update row (server-served APK, no adb). */
    appUpdateState: AppUpdateState = AppUpdateState.Idle,
    onCheckAppUpdate: () -> Unit = {},
    onDownloadAppUpdate: () -> Unit = {},
    onInstallAppUpdate: () -> Unit = {},
    /** One-line startup health summary (recovery mode / last phase / crash). */
    startupHealth: String = "",
    /** YouTube Music account row (cookie lives on the server). */
    accountStatus: com.wearsic.app.model.AccountStatus? = null,
    onOpenAccount: () -> Unit = {},
    /** Opt-in: report listened songs to YouTube Music for personalization. */
    shareListeningEnabled: Boolean = false,
    onShareListeningToggled: (Boolean) -> Unit = {},
    /** Whether Home shows the "New for you" shelf. */
    showNewForYouEnabled: Boolean = true,
    onShowNewForYouToggled: (Boolean) -> Unit = {},
    /** Black canvas + glossy grey cards instead of violet obsidian. */
    glossyGreySurfaces: Boolean = false,
    onGlossyGreyToggled: (Boolean) -> Unit = {},
    /** Spatial effect: rotate the stereo field (headphones only). */
    spatialEnabled: Boolean = false,
    onSpatialToggled: (Boolean) -> Unit = {},
    spatialRotationMs: Int = 8000,
    onSpatialRotationChanged: (Int) -> Unit = {},
    /** Opens the Statistics screen (plays / top artists / weekly digest). */
    onOpenStats: () -> Unit = {},
    /** Current equalizer sound mode (Equalizer screen entry subtitle). */
    equalizerMode: com.wearsic.app.media.audio.EqualizerMode =
        com.wearsic.app.media.audio.EqualizerMode.OFF,
    onOpenEqualizer: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showClearDownloadsConfirm by remember { mutableStateOf(false) }
    var showAppColors by remember { mutableStateOf(false) }
    var showTextColors by remember { mutableStateOf(false) }
    var downloadsClearedMessage by remember { mutableStateOf<String?>(null) }
    var showNewProfileDialog by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }
    var profileToDelete by remember { mutableStateOf<com.wearsic.app.data.ServerProfile?>(null) }

    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // ── Editor state ─────────────────────────────────────────────────────
    // Both text fields below are persisted asynchronously (DataStore): the
    // saved value flows back milliseconds after every write. The old code
    // bound the editable text straight to that flow (`remember(serverUrl)`),
    // so an emission carrying an older value reset the field mid-typing —
    // characters visibly vanished ("it backspaces itself"). These holders
    // make the local text authoritative while the field is focused, and
    // inbound values are adopted only when they are not racing our own save.
    val urlField = rememberGuardedTextFieldState(serverUrl)
    val keyField = rememberGuardedTextFieldState(apiKey)

    /**
     * Validates and persists the URL field. Invalid input is reported inline
     * and never written, so a half-typed address can no longer replace the
     * working one. Blank clears the setting on purpose.
     */
    fun commitUrl() {
        val raw = urlField.text.trim()
        if (raw.isEmpty()) {
            urlField.error = null
            urlField.text = ""
            urlField.pendingCommit = ""
            onServerUrlChanged("")
            return
        }
        Validation.validateServerUrl(raw).fold(
            onSuccess = { normalized ->
                urlField.error = null
                urlField.text = normalized
                urlField.pendingCommit = normalized
                if (normalized != serverUrl) onServerUrlChanged(normalized)
            },
            onFailure = { throwable ->
                urlField.error = (throwable as? WearsicError)?.getDisplayMessage()
                    ?: "Not a valid server address"
            }
        )
    }

    fun commitApiKey() {
        val raw = keyField.text.trim()
        if (raw.isEmpty()) {
            keyField.error = null
            keyField.text = ""
            keyField.pendingCommit = ""
            onApiKeyChanged("")
            return
        }
        Validation.validateApiKey(raw).fold(
            onSuccess = { normalized ->
                keyField.error = null
                keyField.text = normalized
                keyField.pendingCommit = normalized
                if (normalized != apiKey) onApiKeyChanged(normalized)
            },
            onFailure = { throwable ->
                keyField.error = (throwable as? WearsicError)?.getDisplayMessage()
                    ?: "Not a valid API key"
            }
        )
    }

    /**
     * Tests the address the user SEES (validated first), not the last
     * persisted one — previously a freshly typed URL was silently ignored
     * until it happened to have been saved.
     */
    fun testConnectionNow() {
        val raw = urlField.text.trim()
        if (raw.isEmpty()) {
            urlField.error = "Enter the server address first"
            return
        }
        Validation.validateServerUrl(raw).fold(
            onSuccess = { normalized ->
                urlField.error = null
                urlField.text = normalized
                urlField.pendingCommit = normalized
                onTestConnection(normalized)
            },
            onFailure = { throwable ->
                urlField.error = (throwable as? WearsicError)?.getDisplayMessage()
                    ?: "Not a valid server address"
            }
        )
    }

    // Never lose a finished edit: leaving the screen commits whatever is in
    // the fields, exactly like pressing Done.
    DisposableEffect(Unit) {
        onDispose {
            commitUrl()
            commitApiKey()
        }
    }

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier
            .fillMaxSize()
            .background(WearsicAppBackground)
    ) {
        ScalingLazyColumn(
            state = listState,
            // No auto-centering: the framework otherwise anchors item 1 to the
            // viewport centre, pushing the header (and the clock) off the top
            // of the round face. We pin the list with an explicit content
            // padding instead.
            autoCentering = null,
            modifier = Modifier
                .fillMaxSize()
                .wearsicEntrance()
                .wearsicRotaryScroll(listState),
            contentPadding = rememberWearsicListContentPadding(it),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Header
            item {
                WearsicScreenHeader(
                    title = "Settings",
                    subtitle = "Server & Storage"
                )
            }

            // ── Connection ───────────────────────────────────────────
            item {
                Text(
                    text = "CONNECTION",
                    color = LocalWearsicAccent.current,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Server URL Input Field (Fully Keyboard-enabled)
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(if (urlField.focused) LocalFlagshipColors.current.surfaceRaised else LocalFlagshipColors.current.surface)
                            .border(
                                1.dp,
                                when {
                                    urlField.error != null -> WearsicError
                                    urlField.focused -> LocalWearsicAccent.current
                                    else -> LocalFlagshipColors.current.hairline
                                },
                                CircleShape
                            )
                            .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 6.dp)
                            .testTag("settings_server_url_container"),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Dns,
                                contentDescription = "Server URL Icon",
                                tint = when {
                                    urlField.error != null -> WearsicError
                                    urlField.focused -> LocalWearsicAccent.current
                                    else -> wearsicSecondaryText()
                                },
                                modifier = Modifier.size(16.dp)
                            )

                            Spacer(modifier = Modifier.width(8.dp))

                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = "Server URL",
                                    color = LocalFlagshipColors.current.textMuted,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold
                                )

                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (urlField.text.isEmpty()) {
                                        Text(
                                            text = "Enter URL...",
                                            color = LocalFlagshipColors.current.textMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1
                                        )
                                    }

                                    BasicTextField(
                                        value = urlField.text,
                                        onValueChange = {
                                            urlField.text = it
                                            // Editing again clears a stale
                                            // validation message.
                                            if (urlField.error != null) urlField.error = null
                                        },
                                        singleLine = true,
                                        textStyle = TextStyle(
                                            color = LocalFlagshipColors.current.textPrimary,
                                            fontFamily = FlagshipBodyFont,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                        cursorBrush = SolidColor(LocalWearsicAccent.current),
                                        keyboardOptions = KeyboardOptions(
                                            imeAction = ImeAction.Done
                                        ),
                                        keyboardActions = KeyboardActions(
                                            onDone = {
                                                keyboardController?.hide()
                                                commitUrl()
                                            }
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .onFocusChanged { focusState ->
                                                val wasFocused = urlField.focused
                                                urlField.focused = focusState.isFocused
                                                if (wasFocused && !focusState.isFocused) commitUrl()
                                            }
                                            .testTag("settings_server_url")
                                    )
                                }
                            }

                            if (urlField.text.isNotEmpty()) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Clear URL",
                                    tint = wearsicSecondaryText(),
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            urlField.text = ""
                                            urlField.error = null
                                            urlField.pendingCommit = ""
                                            onServerUrlChanged("")
                                        }
                                        .testTag("settings_server_url_clear")
                                )
                            }
                        }
                    }

                    if (urlField.error != null) {
                        Row(
                            modifier = Modifier
                                .padding(top = 3.dp, start = 10.dp)
                                .testTag("settings_server_url_error"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Warning,
                                contentDescription = null,
                                tint = WearsicError,
                                modifier = Modifier.size(11.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = urlField.error ?: "",
                                color = WearsicError,
                                fontSize = 9.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Test Connection Button
            item {
                when (connectionTestState) {
                    is ConnectionTestState.Idle -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                                // Same fill as the search bar: black glass, not
                                // a solid accent pill.
                                .background(LocalFlagshipColors.current.glassFill)
                                .border(1.dp, LocalFlagshipColors.current.hairline, CircleShape)
                                .wearsicClickable { testConnectionNow() }
                                .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
                                .testTag("settings_test_connection"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.NetworkCheck,
                                    contentDescription = "Test Connection",
                                    tint = LocalFlagshipColors.current.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Test Connection",
                                    color = LocalFlagshipColors.current.textPrimary,
                                    fontFamily = FlagshipDisplayFont,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    is ConnectionTestState.Testing -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.surface)
                                .border(1.dp, LocalWearsicAccent.current, CircleShape)
                                .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
                                .testTag("settings_test_connection_testing"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Connecting...",
                                    color = LocalFlagshipColors.current.textPrimary,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                    is ConnectionTestState.Success -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.surface)
                                .border(1.dp, WearsicSuccess, CircleShape)
                                .wearsicClickable { testConnectionNow() }
                                .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
                                .testTag("settings_test_connection_success"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Success",
                                    tint = WearsicSuccess,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Connected (${connectionTestState.version})",
                                    color = WearsicSuccess,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    is ConnectionTestState.Error -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.surface)
                                .border(1.dp, WearsicError, CircleShape)
                                .wearsicClickable { testConnectionNow() }
                                .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
                                .testTag("settings_test_connection_error"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Warning,
                                    contentDescription = "Failed",
                                    tint = WearsicError,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Failed: ${connectionTestState.message}",
                                    color = WearsicError,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // API Key Field (optional security)
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(if (keyField.focused) LocalFlagshipColors.current.surfaceRaised else LocalFlagshipColors.current.surface)
                            .border(
                                1.dp,
                                when {
                                    keyField.error != null -> WearsicError
                                    keyField.focused -> LocalWearsicAccent.current
                                    else -> LocalFlagshipColors.current.hairline
                                },
                                CircleShape
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("settings_api_key_container"),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "API Key (optional)",
                                color = LocalFlagshipColors.current.textMuted,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                            BasicTextField(
                                value = keyField.text,
                                onValueChange = {
                                    keyField.text = it
                                    if (keyField.error != null) keyField.error = null
                                },
                                singleLine = true,
                                textStyle = TextStyle(color = LocalFlagshipColors.current.textPrimary, fontSize = 11.sp),
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(
                                    imeAction = ImeAction.Done,
                                    keyboardType = KeyboardType.Password
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        keyboardController?.hide()
                                        commitApiKey()
                                    }
                                ),
                                cursorBrush = SolidColor(LocalWearsicAccent.current),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { focusState ->
                                        val wasFocused = keyField.focused
                                        keyField.focused = focusState.isFocused
                                        if (wasFocused && !focusState.isFocused) commitApiKey()
                                    }
                                    .testTag("settings_api_key")
                            )
                        }
                    }

                    if (keyField.error != null) {
                        Row(
                            modifier = Modifier
                                .padding(top = 3.dp, start = 10.dp)
                                .testTag("settings_api_key_error"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Warning,
                                contentDescription = null,
                                tint = WearsicError,
                                modifier = Modifier.size(11.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = keyField.error ?: "",
                                color = WearsicError,
                                fontSize = 9.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Storage Stats Pill
            item {
                SettingsPillItem(
                    title = "Storage",
                    subtitle = "Downloads & cache",
                    icon = Icons.Rounded.SdStorage,
                    onClick = onOpenStorage,
                    testTag = "settings_storage",
                    showChevron = true
                )
            }

            // Engine dashboard: live /health + /ready straight from the server
            item {
                SettingsPillItem(
                    title = "Engine",
                    subtitle = (connectionTestState as? ConnectionTestState.Success)
                        ?.let { "v${it.version} · connected" }
                        ?: "Health & extractor",
                    icon = Icons.Rounded.MonitorHeart,
                    onClick = onOpenServerDashboard,
                    testTag = "settings_dashboard",
                    showChevron = true
                )
            }

            // YouTube Music account: liked songs + home picks on the watch.
            item {
                SettingsPillItem(
                    title = "Account",
                    subtitle = when {
                        accountStatus?.connected == true ->
                            accountStatus.accountName ?: "YouTube Music"
                        accountStatus?.hasCookie == true -> "Login expired"
                        else -> "Liked songs & picks"
                    },
                    icon = Icons.Rounded.AccountCircle,
                    avatarUrl = accountStatus?.accountThumbnail,
                    onClick = onOpenAccount,
                    testTag = "settings_account",
                    showChevron = true
                )
            }

            // ── Appearance ───────────────────────────────────────────────
            item {
                Text(
                    text = "APPEARANCE",
                    color = LocalWearsicAccent.current,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Dynamic accent toggle (opt-in theme-from-artwork)
            item {
                SettingsPillItem(
                    title = "Dynamic accent",
                    subtitle = if (dynamicColorEnabled) "On · album art" else "Off · fixed violet",
                    icon = Icons.Rounded.Palette,
                    iconTint = if (dynamicColorEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onDynamicColorToggled(!dynamicColorEnabled) },
                    testTag = "settings_dynamic_color"
                )
            }

            // Surface style: violet obsidian (default) or the neutral
            // black + glossy grey look familiar from Google's dark apps.
            item {
                SettingsPillItem(
                    title = "Grey surfaces",
                    subtitle = if (glossyGreySurfaces) "On · black + glossy grey" else "Off · violet obsidian",
                    icon = Icons.Rounded.DarkMode,
                    iconTint = if (glossyGreySurfaces) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onGlossyGreyToggled(!glossyGreySurfaces) },
                    testTag = "settings_glossy_grey"
                )
            }

            // Colours live behind compact rows: the watch face is small, so
            // the swatch grids only open on request instead of always eating
            // half the screen.
            val appColourName = WearsicAppColorChoices
                .firstOrNull { it.second.toArgb() == (userAccentArgb ?: WearsicDefaultAccent.toArgb()) }
                ?.first ?: "White"
            item {
                SettingsPillItem(
                    title = "App colour",
                    subtitle = if (showAppColors) "Tap to close" else appColourName,
                    icon = Icons.Rounded.Palette,
                    iconTint = Color(userAccentArgb ?: WearsicDefaultAccent.toArgb()),
                    showChevron = true,
                    onClick = { showAppColors = !showAppColors },
                    testTag = "settings_app_colour"
                )
            }
            if (showAppColors) {
                item {
                    val paletteShape = RoundedCornerShape(WearsicDimens.CardRadius)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(paletteShape)
                            .background(Brush.verticalGradient(listOf(LocalFlagshipColors.current.surfaceRaised, LocalFlagshipColors.current.surface)))
                            .border(1.dp, LocalFlagshipColors.current.hairline, paletteShape)
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        WearsicAppColorChoices.chunked(4).forEach { rowColors ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                rowColors.forEach { (name, color) ->
                                    AppColorSwatch(
                                        name = name,
                                        color = color,
                                        selected = color.toArgb() ==
                                            (userAccentArgb ?: WearsicDefaultAccent.toArgb()),
                                        onClick = { onUserAccentSelected(color.toArgb()) },
                                        testTag = "settings_color_${name.lowercase()}",
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                        if (dynamicColorEnabled) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Dynamic accent applies to Now Playing artwork.",
                                color = LocalFlagshipColors.current.textMuted,
                                fontFamily = FlagshipBodyFont,
                                fontSize = 10.sp,
                                lineHeight = 13.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 12.dp)
                            )
                        }
                    }
                }
            }

            // Text colour: the whole text hierarchy re-tints while the accent
            // (icons, chips, progress) stays put.
            val textColourName = WearsicTextColorChoices.firstOrNull {
                it.second.toArgb() == textColorArgb
            }?.first ?: "Default"
            item {
                SettingsPillItem(
                    title = "Text colour",
                    subtitle = if (showTextColors) "Tap to close" else textColourName,
                    icon = Icons.Rounded.TextFields,
                    iconTint = textColorArgb?.let { Color(it) }
                        ?: LocalFlagshipColors.current.textPrimary,
                    showChevron = true,
                    onClick = { showTextColors = !showTextColors },
                    testTag = "settings_text_colour"
                )
            }
            if (showTextColors) {
                item {
                    val textShape = RoundedCornerShape(WearsicDimens.CardRadius)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(textShape)
                            .background(Brush.verticalGradient(listOf(LocalFlagshipColors.current.surfaceRaised, LocalFlagshipColors.current.surface)))
                            .border(1.dp, LocalFlagshipColors.current.hairline, textShape)
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        WearsicTextColorChoices.chunked(4).forEach { rowColors ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                rowColors.forEach { (name, color) ->
                                    val isDefault = color == WearsicDefaultTextColor
                                    AppColorSwatch(
                                        name = name,
                                        color = color,
                                        selected = if (isDefault) {
                                            textColorArgb == null || textColorArgb == color.toArgb()
                                        } else {
                                            textColorArgb == color.toArgb()
                                        },
                                        onClick = {
                                            onTextColorSelected(if (isDefault) null else color.toArgb())
                                        },
                                        testTag = "settings_text_color_${name.lowercase()}",
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Live search suggestions toggle
            item {
                SettingsPillItem(
                    title = "Search hints",
                    subtitle = if (searchSuggestionsEnabled) "On · live results" else "Off · on search",
                    icon = Icons.Rounded.AutoAwesome,
                    iconTint = if (searchSuggestionsEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onSearchSuggestionsToggled(!searchSuggestionsEnabled) },
                    testTag = "settings_search_suggestions"
                )
            }

            // Personalization opt-in: real listening history is reported to
            // the server (which forwards it to YouTube Music when
            // WEARSIC_SEND_HISTORY is enabled). Playback NEVER likes a song
            // on its own — liking stays an explicit heart tap.
            item {
                SettingsPillItem(
                    title = "New for you",
                    subtitle = if (showNewForYouEnabled) "On · home picks" else "Off · hidden",
                    icon = Icons.Rounded.AutoAwesome,
                    iconTint = if (showNewForYouEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onShowNewForYouToggled(!showNewForYouEnabled) },
                    testTag = "settings_show_new_for_you"
                )
            }

            item {
                SettingsPillItem(
                    title = "Listening sync",
                    subtitle = if (shareListeningEnabled) "On · listening history" else "Off · not shared",
                    icon = Icons.Rounded.AutoAwesome,
                    iconTint = if (shareListeningEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onShareListeningToggled(!shareListeningEnabled) },
                    testTag = "settings_share_listening"
                )
            }

            // Spatial effect: off by default (continuous DSP on a watch battery).
            item {
                SettingsPillItem(
                    title = "Spatial effect",
                    subtitle = if (spatialEnabled) "On · rotating" else "Off · stereo",
                    icon = Icons.Rounded.Headphones,
                    iconTint = if (spatialEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onSpatialToggled(!spatialEnabled) },
                    testTag = "settings_spatial"
                )
            }

            // Statistics: plays, top artists, weekly digest.
            item {
                SettingsPillItem(
                    title = "Statistics",
                    subtitle = "Your week in music",
                    icon = Icons.Rounded.BarChart,
                    onClick = onOpenStats,
                    testTag = "settings_stats"
                )
            }

            // Equalizer + loudness: opens the sound-mode screen.
            item {
                SettingsPillItem(
                    title = "Equalizer",
                    subtitle = if (equalizerMode == com.wearsic.app.media.audio.EqualizerMode.OFF) {
                        "Off · true original sound"
                    } else {
                        equalizerMode.title
                    },
                    icon = Icons.Rounded.GraphicEq,
                    iconTint = if (equalizerMode != com.wearsic.app.media.audio.EqualizerMode.OFF) {
                        LocalWearsicAccent.current
                    } else {
                        LocalFlagshipColors.current.textMuted
                    },
                    onClick = onOpenEqualizer,
                    testTag = "settings_equalizer"
                )
            }

            if (spatialEnabled) {
                // One row with the CURRENT value in the title: three tiny
                // chips clipped their labels on the round face.
                item {
                    SettingsPillItem(
                        title = "Spatial turn speed",
                        subtitle = "${spatialRotationMs / 1000}s per turn",
                        icon = Icons.Rounded.Timer,
                        onClick = {
                            onSpatialRotationChanged(
                                when (spatialRotationMs) {
                                    4000 -> 8000
                                    8000 -> 12000
                                    else -> 4000
                                }
                            )
                        },
                        testTag = "settings_spatial_rotation"
                    )
                }
            }

            // Bezel scroll direction — 1.9.44 rolled a forced direction
            // flip and the wrist disagreed; a feel preference like this can
            // never be verified over adb, so it is the user's switch.
            item {
                SettingsPillItem(
                    title = "Bezel scroll",
                    subtitle = if (rotaryDirectionInverted) {
                        "Crown: reversed"
                    } else {
                        "Crown: standard"
                    },
                    icon = Icons.Rounded.SwapVert,
                    iconTint = if (rotaryDirectionInverted) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onRotaryDirectionToggled(!rotaryDirectionInverted) },
                    testTag = "settings_rotary_direction"
                )
            }

            // Offline lyrics (user setting): tap cycles OFF → with downloads
            // → everywhere. OFF is the update default (never changes existing
            // behavior); WITH_DOWNLOADS caches a song's lyrics as part of its
            // download; ALWAYS additionally caches lyrics when the lyrics
            // screen itself loads them (covers streamed songs too). Cached
            // lyrics let downloaded songs show them with no server in reach.
            item {
                val lyricsModeName = when (lyricsDownloadMode) {
                    com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_WITH_DOWNLOADS -> "With Songs"
                    com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_ALWAYS -> "Everywhere"
                    else -> "Off"
                }
                val lyricsModeSubtitle = when (lyricsDownloadMode) {
                    com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_WITH_DOWNLOADS ->
                        "With songs · cached"
                    com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_ALWAYS ->
                        "Always · cached"
                    else -> "Off · online only"
                }
                SettingsPillItem(
                    title = "Lyrics downloads",
                    subtitle = lyricsModeSubtitle,
                    icon = Icons.Rounded.DownloadDone,
                    iconTint = if (lyricsDownloadMode != com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_OFF)
                        LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = {
                        val next = when (lyricsDownloadMode) {
                            com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_OFF ->
                                com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_WITH_DOWNLOADS
                            com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_WITH_DOWNLOADS ->
                                com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_ALWAYS
                            else -> com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_OFF
                        }
                        onLyricsDownloadModeChanged(next)
                    },
                    testTag = "settings_lyrics_downloads"
                )
            }

            // ── Server Profiles ───────────────────────────────────────────
            item {
                Text(
                    text = "SERVER PROFILES",
                    color = LocalWearsicAccent.current,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            item {
                SettingsPillItem(
                    title = "Save as profile",
                    subtitle = "Name this server",
                    icon = Icons.Rounded.Add,
                    onClick = { showNewProfileDialog = true },
                    testTag = "settings_save_profile"
                )
            }

            profiles.forEach { profile ->
                item(key = profile.id) {
                    ServerProfileRow(
                        profile = profile,
                        isActive = profile.url == serverUrl,
                        onClick = {
                            // The guarded fields only adopt store values
                            // while unfocused with no save in flight: without
                            // this, tapping a profile while the URL field
                            // still holds focus left the old text in place
                            // ("clicking a profile doesn't fill the URL").
                            urlField.pendingCommit = null
                            keyField.pendingCommit = null
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            onApplyProfile(profile)
                        },
                        onDelete = { profileToDelete = profile }
                    )
                }
            }

            // ── Offline Audio ────────────────────────────────────────────
            item {
                Text(
                    text = "OFFLINE AUDIO",
                    color = LocalWearsicAccent.current,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Auto-Cache Toggle Pill
            item {
                SettingsPillItem(
                    title = "Auto-save songs",
                    subtitle = if (autoCacheEnabled) {
                        "On · saves all plays"
                    } else {
                        "Off · nothing saved"
                    },
                    icon = Icons.Rounded.AutoAwesome,
                    iconTint = if (autoCacheEnabled) LocalWearsicAccent.current else LocalFlagshipColors.current.textMuted,
                    onClick = { onAutoCacheToggled(!autoCacheEnabled) },
                    testTag = "settings_auto_cache"
                )
            }

            // Offline song limit Pill
            item {
                val offlineLimits = listOf(15, 30, 50, 100)
                SettingsPillItem(
                    title = "Offline limit",
                    subtitle = "$offlineLimitSongs songs · tap",
                    icon = Icons.Rounded.DownloadDone,
                    iconTint = LocalWearsicAccent.current,
                    onClick = {
                        val idx = offlineLimits.indexOf(offlineLimitSongs)
                        val next = offlineLimits[(idx + 1).coerceAtLeast(0) % offlineLimits.size]
                        onOfflineLimitChanged(next)
                    },
                    testTag = "settings_offline_limit"
                )
            }

            // Clear Downloads Pill
            item {
                if (showClearDownloadsConfirm) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(WearsicError.copy(alpha = 0.2f))
                            .border(1.dp, WearsicError, CircleShape)
                            .wearsicClickable {
                                onClearDownloads()
                                showClearDownloadsConfirm = false
                                downloadsClearedMessage = "Downloads Cleared"
                            }
                            .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
                            .testTag("confirm_clear_downloads"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Confirm Delete All Downloads",
                            color = WearsicError,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    SettingsPillItem(
                        title = if (downloadsClearedMessage != null) downloadsClearedMessage!! else "Clear Downloads",
                        subtitle = if (downloadsClearedMessage != null) "All offline files deleted" else "Remove offline files",
                        icon = Icons.Rounded.Delete,
                        iconTint = if (downloadsClearedMessage != null) WearsicError else LocalWearsicAccent.current,
                        onClick = {
                            showClearDownloadsConfirm = true
                        },
                        testTag = "settings_clear_downloads"
                    )
                }
            }

            // Watch-app self-update: the APK comes from the Wearsic server the
            // watch already uses, then the watch's own package installer asks
            // for confirmation. No adb, no browser, no second address.
            item {
                val accent = LocalWearsicAccent.current
                val muted = LocalFlagshipColors.current.textMuted
                val updateTitle: String
                val updateSubtitle: String
                val updateTint: Color
                val updateAction: () -> Unit
                when (val update = appUpdateState) {
                    is AppUpdateState.Idle -> {
                        updateTitle = "App Update"
                        updateSubtitle = "Tap to check for updates"
                        updateTint = muted
                        updateAction = onCheckAppUpdate
                    }
                    is AppUpdateState.Checking -> {
                        updateTitle = "App Update"
                        updateSubtitle = "Checking for updates…"
                        updateTint = muted
                        updateAction = {}
                    }
                    is AppUpdateState.UpToDate -> {
                        updateTitle = "App Update"
                        updateSubtitle = "Up to date · v${BuildConfig.VERSION_NAME}"
                        updateTint = WearsicSuccess
                        updateAction = onCheckAppUpdate
                    }
                    is AppUpdateState.Available -> {
                        updateTitle = "Update v${update.versionName}"
                        updateSubtitle = if (update.sizeBytes > 0) {
                            "Tap to download · ${update.sizeBytes / (1024 * 1024)} MB"
                        } else {
                            "Tap to download"
                        }
                        updateTint = accent
                        updateAction = onDownloadAppUpdate
                    }
                    is AppUpdateState.Downloading -> {
                        updateTitle = "Downloading v${update.versionName}"
                        updateSubtitle = if (update.progress >= 0) {
                            "${update.progress}% · keep the watch nearby"
                        } else {
                            "Downloading…"
                        }
                        updateTint = accent
                        updateAction = {}
                    }
                    is AppUpdateState.ReadyToInstall -> {
                        updateTitle = "Update v${update.versionName}"
                        updateSubtitle = "Tap to install"
                        updateTint = WearsicSuccess
                        updateAction = onInstallAppUpdate
                    }
                    is AppUpdateState.Installing -> {
                        updateTitle = "Update v${update.versionName}"
                        updateSubtitle = "Confirm in the installer…"
                        updateTint = accent
                        updateAction = {}
                    }
                    is AppUpdateState.Error -> {
                        updateTitle = "App Update"
                        updateSubtitle = update.message
                        updateTint = WearsicError
                        updateAction = onCheckAppUpdate
                    }
                }
                SettingsPillItem(
                    title = updateTitle,
                    subtitle = updateSubtitle,
                    icon = Icons.Rounded.SystemUpdate,
                    iconTint = updateTint,
                    onClick = updateAction,
                    testTag = "settings_app_update",
                    subtitleMaxLines = 2
                )
            }

            // Build Info Footer
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Wearsic v${BuildConfig.VERSION_NAME}",
                        color = LocalFlagshipColors.current.textMuted,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center
                    )
                    // Diagnostics: only shown when a previous startup crashed
                    // or stalled, so it is invisible on healthy devices.
                    if (startupHealth.isNotBlank()) {
                        Text(
                            text = startupHealth,
                            color = LocalFlagshipColors.current.textMuted.copy(alpha = 0.8f),
                            fontSize = 8.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }

            // Bottom Spacing
            item {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        // ── New profile dialog ──────────────────────────────────────────
        if (showNewProfileDialog) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .clickable { showNewProfileDialog = false },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .clip(CircleShape)
                        .background(LocalFlagshipColors.current.surface)
                        .border(1.dp, LocalWearsicAccent.current.copy(alpha = 0.5f), CircleShape)
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(
                        text = "Save Server Profile",
                        color = LocalFlagshipColors.current.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = WearsicDimens.TouchTarget)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.35f))
                            .border(1.dp, LocalWearsicAccent.current.copy(alpha = 0.4f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        androidx.compose.foundation.text.BasicTextField(
                            value = newProfileName,
                            onValueChange = { newProfileName = it },
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = LocalFlagshipColors.current.textPrimary,
                                fontSize = 12.sp
                            ),
                            cursorBrush = SolidColor(LocalWearsicAccent.current),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { innerTextField ->
                                if (newProfileName.isEmpty()) {
                                    Text("Profile name...", color = LocalFlagshipColors.current.textMuted, fontSize = 12.sp)
                                }
                                innerTextField()
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = WearsicDimens.TouchTarget)
                                .clip(CircleShape)
                                .background(LocalWearsicAccent.current)
                                .wearsicClickable {
                                    val name = newProfileName.trim()
                                    if (name.isNotBlank()) {
                                        onSaveProfile(name)
                                        newProfileName = ""
                                        showNewProfileDialog = false
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Save", color = LocalFlagshipColors.current.textOnAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            modifier = Modifier
                                .heightIn(min = WearsicDimens.TouchTarget)
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.glassFill)
                                .border(1.dp, LocalFlagshipColors.current.glassBorder, CircleShape)
                                .wearsicClickable { showNewProfileDialog = false; newProfileName = "" }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Cancel", color = LocalFlagshipColors.current.textPrimary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // ── Delete-profile confirmation ──────────────────────────────────
        profileToDelete?.let { p ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .clickable { profileToDelete = null },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .clip(CircleShape)
                        .background(LocalFlagshipColors.current.surface)
                        .border(1.dp, WearsicError.copy(alpha = 0.5f), CircleShape)
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(
                        text = "Delete \"${p.name}\"?",
                        color = LocalFlagshipColors.current.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = WearsicDimens.TouchTarget)
                                .clip(CircleShape)
                                .background(WearsicError.copy(alpha = 0.25f))
                                .border(1.dp, WearsicError, CircleShape)
                                .wearsicClickable {
                                    onRemoveProfile(p.id)
                                    profileToDelete = null
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Delete", color = WearsicError, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            modifier = Modifier
                                .heightIn(min = WearsicDimens.TouchTarget)
                                .clip(CircleShape)
                                .background(LocalFlagshipColors.current.glassFill)
                                .border(1.dp, LocalFlagshipColors.current.glassBorder, CircleShape)
                                .wearsicClickable { profileToDelete = null }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Cancel", color = LocalFlagshipColors.current.textPrimary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }


    }
}

/**
 * One saved server profile row in the original pill language. The wide
 * left/centre area applies the profile on tap; the trailing icon deletes it
 * (deletion asks for confirmation). The active profile is highlighted.
 */
@Composable
private fun ServerProfileRow(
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
private fun SettingsPillItem(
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
            .border(1.dp, LocalFlagshipColors.current.glassBorder.copy(alpha = 0.5f), cardShape)
            .wearsicClickable(onClick = onClick)
            .padding(horizontal = WearsicDimens.ScreenPaddingH, vertical = 10.dp)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Material 3 filled-tonal icon container (or the real avatar).
            Box(
                modifier = Modifier
                    .size(34.dp)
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
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = LocalFlagshipColors.current.textPrimary,
                    fontFamily = FlagshipDisplayFont,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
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
private class GuardedTextFieldState(initial: String) {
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
private fun rememberGuardedTextFieldState(external: String): GuardedTextFieldState {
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
private fun AppColorSwatch(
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

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true)
@Composable
fun SettingsScreenPreview() {
    WearsicTheme {
        SettingsScreen()
    }
}
