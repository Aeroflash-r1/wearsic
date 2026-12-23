package com.wearsic.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.currentBackStackEntryAsState
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.wearsic.app.MainActivity
import com.wearsic.app.data.db.DownloadState
import com.wearsic.app.model.Playlist
import com.wearsic.app.ui.screens.AlbumsScreen
import com.wearsic.app.ui.screens.ArtistDetailScreen
import com.wearsic.app.ui.screens.EqualizerScreen
import com.wearsic.app.ui.screens.StatsScreen
import com.wearsic.app.ui.screens.ArtistsScreen
import com.wearsic.app.ui.screens.DownloadsScreen
import com.wearsic.app.ui.screens.FavoritesScreen
import com.wearsic.app.ui.screens.AccountScreen
import com.wearsic.app.ui.screens.LibraryScreen
import com.wearsic.app.ui.screens.MixScreen
import com.wearsic.app.ui.screens.PlayerScreen
import com.wearsic.app.ui.screens.PlaylistDetailScreen
import com.wearsic.app.ui.screens.PlaylistsScreen
import com.wearsic.app.ui.screens.QueueScreen
import com.wearsic.app.ui.screens.RecommendationsScreen
import com.wearsic.app.ui.screens.SearchScreen
import com.wearsic.app.ui.screens.ServerDashboardScreen
import com.wearsic.app.ui.screens.SettingsScreen
import com.wearsic.app.ui.screens.StorageStatsContent
import com.wearsic.app.ui.screens.VolumeScreen
import com.wearsic.app.ui.screens.WearsicHubScreen
import com.wearsic.app.ui.theme.LocalWearsicAccent
import com.wearsic.app.ui.theme.LocalWearsicDynamicAccent
import com.wearsic.app.ui.theme.WearsicDefaultAccent
import com.wearsic.app.ui.theme.WearsicTheme
import com.wearsic.app.ui.theme.WearsicSolarCoral
import com.wearsic.app.ui.util.ArtworkColors
import com.wearsic.app.ui.util.loadArtworkColors
import com.wearsic.app.ui.util.LocalRotaryDirectionInverted
import com.wearsic.app.ui.util.rememberCompositionActive
import com.wearsic.app.ui.viewmodel.WearsicPlayerViewModel

/**
 * How often the Hub re-checks the self-hosted server while it is actually on
 * screen, and how much longer it waits after an unreachable answer. The old
 * hardcoded 20s also ran while the watch screen was off (see
 * [WearsicApp]'s Hub composable).
 *
 * Raised for battery: every probe wakes WiFi on a watch, and a health answer
 * that is a minute old is still useful. The server itself stays cheap to ask.
 */
private const val SERVER_PROBE_INTERVAL_MS = 60_000L
private const val SERVER_PROBE_BACKOFF_MS = 120_000L

/**
 * Accent precedence, pure for tests:
 *  1. Dynamic (toggle or "Artwork (auto)" pick) with a real extracted
 *     artwork accent -> artwork accent.
 *  2. Any saved user accent (catalog pick OR an artwork colour saved
 *     from the Player — both are deliberate user choices and must stick
 *     across opens; the old Aurora-catalog gate silently dropped
 *     artwork-saved colours back to white every cold start).
 *  3. Default accent.
 */
internal fun resolveEffectiveAccent(
    dynamicAccentWanted: Boolean,
    artworkAccent: Color?,
    savedAccentArgb: Int?,
    artworkModeSelected: Boolean,
): Color = when {
    dynamicAccentWanted && artworkAccent != null -> artworkAccent
    savedAccentArgb != null && !artworkModeSelected -> Color(savedAccentArgb)
    else -> WearsicDefaultAccent
}

@Composable
fun WearsicApp(
    modifier: Modifier = Modifier,
    playerViewModel: WearsicPlayerViewModel = viewModel(),
    timeText: @Composable () -> Unit = {
        val base = LocalDensity.current
        // Slightly larger than the old 0.85 shrink: the time at the top of
        // every screen was hard to read at a glance on the round face.
        val scaledDensity = remember(base.density) { Density(base.density, fontScale = 1.0f) }
        CompositionLocalProvider(LocalDensity provides scaledDensity) {
            // No background pill: Wear's TimeText default paints the screen
            // background behind the clock, which read as a black capsule
            // sitting on top of the full-bleed artist artwork. The text has a
            // shadow-free white fill and every screen keeps its own top
            // contrast scrim, so transparent stays legible.
            TimeText(backgroundColor = Color.Transparent)
        }
    }
) {
    val navController = rememberSwipeDismissableNavController()
    // Which Hub section (Home / Library / Search / Mix) is showing. Hoisted
    // so a tap inside the Hub switches the TAB instead of pushing the legacy
    // standalone Library/Search/Made-For-You routes.
    val playbackVM = playerViewModel.playbackViewModel
    val libraryVM = playerViewModel.libraryViewModel
    val downloadsVM = playerViewModel.downloadsViewModel
    val settingsVM = playerViewModel.settingsViewModel

    // Root shell observes ONLY app-wide theme/input preferences and a stable
    // playback projection (positionMs zeroed) so 2s playback ticks, search
    // typing, lyrics sync, and list refreshes never recompose the NavHost.
    val dynamicColorEnabled by settingsVM.dynamicColorEnabled.collectAsStateWithLifecycle()
    val userAccent by settingsVM.userAccent.collectAsStateWithLifecycle()
    val textColor by settingsVM.textColor.collectAsStateWithLifecycle()
    val glossyGrey by settingsVM.glossyGrey.collectAsStateWithLifecycle()
    val monoBw by settingsVM.monoBw.collectAsStateWithLifecycle()
    val liquidGlassEnabled by settingsVM.liquidGlass.collectAsStateWithLifecycle()
    val allowPublicHttp by settingsVM.allowPublicHttp.collectAsStateWithLifecycle()

    val rotaryDirectionInverted by settingsVM.rotaryDirectionInverted.collectAsStateWithLifecycle()

    val playbackStateHolder = playbackVM.uiState.collectAsStateWithLifecycle()
    val stablePlaybackState by remember {
        derivedStateOf { playbackStateHolder.value.copy(currentPositionMs = 0L) }
    }

    // Accent precedence:
    //   1. Dynamic (opt-in) OR "Artwork (auto)" from the catalog: artwork
    //      accent when real colours exist.
    //   2. User-picked app colour from Settings (Aurora catalog).
    //   3. Default Aurora Cyan (flagship signature).
    // Legacy accents saved under the old Solar Ember palette are ignored so
    // upgrading into the Aurora Nocturne design actually looks like Aurora.
    var artworkColors by remember { mutableStateOf(ArtworkColors.Default) }
    val artworkModeSelected = userAccent == com.wearsic.app.ui.theme.ARTWORK_ACCENT_AUTO
    // Dynamic accent (Settings toggle, or the "Artwork (auto)" app colour)
    // re-themes the WHOLE app from the current track's artwork. This used
    // to be Player-only (the shell deliberately pinned the user colour and
    // extraction lived inside the Player), so the toggle appeared to do
    // nothing — the reported "dynamic accent not working" bug. The shell
    // now uses the same effective accent as the Player; artwork colours
    // are extracted at shell level below (Coil-cached, 32 px, per track).
    val dynamicAccentWanted = dynamicColorEnabled || artworkModeSelected
    val effectiveAccent = resolveEffectiveAccent(
        dynamicAccentWanted = dynamicAccentWanted,
        artworkAccent = if (artworkColors.fromArtwork) artworkColors.accent else null,
        savedAccentArgb = userAccent,
        artworkModeSelected = artworkModeSelected,
    )
    // Seed cold-open dynamic accent from the last extracted artwork colour
    // (persisted) so the first frame already carries it — previously every
    // open flashed the default colour, then popped to the artwork colour
    // once Coil extraction finished ("colour changes on every open").
    val lastArtworkAccent by settingsVM.lastArtworkAccent.collectAsStateWithLifecycle()
    LaunchedEffect(lastArtworkAccent) {
        val argb = lastArtworkAccent ?: return@LaunchedEffect
        if (!artworkColors.fromArtwork) {
            artworkColors = ArtworkColors.seeded(Color(argb))
        }
    }

    // Lyric results belong to one track; drop them when the track changes.
    // Reads stablePlaybackState so 2s position ticks do not recompose root.
    val currentTrackId = stablePlaybackState.currentTrack.id
    LaunchedEffect(currentTrackId) {
        playerViewModel.lyricsViewModel.invalidateIfStale(currentTrackId)
    }

    val appContext = LocalContext.current.applicationContext
    // Shell-level artwork palette for dynamic accent. Keyed by artwork URL:
    // a new track cancels the previous load (Coil execute is cancellable)
    // and extracts once (32 px, disk-cached by Coil after the first fetch).
    // Gated on the toggle so dynamic-off pays zero image work for this.
    val currentArtworkUrl = stablePlaybackState.currentTrack.artworkUrl
    LaunchedEffect(currentArtworkUrl, dynamicAccentWanted) {
        if (!dynamicAccentWanted) return@LaunchedEffect
        val loaded = loadArtworkColors(appContext, currentArtworkUrl)
        artworkColors = loaded
        if (loaded.fromArtwork) {
            settingsVM.setLastArtworkAccent(loaded.accent.toArgb())
        }
    }
    LaunchedEffect(Unit) {
        com.wearsic.app.StartupDiagnostics.markUiReady(appContext)
    }
    // Tile taps: observable, so a tap that lands via onNewIntent while the
    // app is already composed is handled immediately (the old one-shot
    // read after a 1.5s delay only ever fired on cold start).
    val pendingTileAction by MainActivity.pendingTileAction
    LaunchedEffect(pendingTileAction) {
        val action = pendingTileAction ?: return@LaunchedEffect
        MainActivity.pendingTileAction.value = null
        if (action == "queue") {
            navController.navigate(Screen.Queue.route) { launchSingleTop = true }
        } else {
            playbackVM.handleTileAction(action)
        }
    }

    // Pairing deep link: wearsic://setup?url=…&key=… is BROWSABLE, so ANY app
    // or web page can fire it. Credentials from a link are therefore never
    // applied directly: validate, then ask the user to confirm (show the
    // target server and whether a key will be saved) before overwriting the
    // current server URL + API key.
    val pendingSetup by MainActivity.pendingSetup
    var setupConfirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(pendingSetup) {
        val (setupUrl, setupKey) = pendingSetup ?: return@LaunchedEffect
        MainActivity.pendingSetup.value = null
        // Validate before prompting: the repository silently drops an
        // address/key it rejects (e.g. plain http to a public host), so an
        // unchecked link would show "Paired" while nothing was saved.
        val cleanUrl = com.wearsic.app.util.Validation.validateServerUrl(setupUrl).getOrNull()
        val cleanKey = if (setupKey.isBlank()) {
            ""
        } else {
            com.wearsic.app.util.Validation.validateApiKey(setupKey).getOrNull()
        }
        if (cleanUrl == null || cleanKey == null) {
            val msg = if (cleanUrl == null) {
                "Pairing rejected: invalid server address"
            } else {
                "Pairing rejected: API key must be 8–256 characters"
            }
            android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_SHORT).show()
        } else {
            setupConfirm = cleanUrl to cleanKey
        }
        navController.navigate(Screen.Settings.route) { launchSingleTop = true }
    }

    val openPlayerRequested by MainActivity.openPlayerRequest
    LaunchedEffect(openPlayerRequested) {
        if (openPlayerRequested) {
            MainActivity.openPlayerRequest.value = false
            navController.navigate(Screen.Player.route) { launchSingleTop = true }
        }
    }

    CompositionLocalProvider(
        LocalWearsicAccent provides effectiveAccent,
        LocalWearsicDynamicAccent provides dynamicColorEnabled,
        com.wearsic.app.ui.theme.LocalLiquidGlassEnabled provides liquidGlassEnabled,
        LocalRotaryDirectionInverted provides rotaryDirectionInverted
    ) {
        WearsicTheme(accent = effectiveAccent, dynamic = dynamicColorEnabled) {
            // Confirmation for a pairing deep link (see pendingSetup above).
            setupConfirm?.let { (confirmUrl, confirmKey) ->
                androidx.wear.compose.material3.AlertDialog(
                    visible = true,
                    onDismissRequest = { setupConfirm = null },
                    title = { androidx.wear.compose.material3.Text("Pair with this server?") },
                    text = {
                        androidx.wear.compose.material3.Text(
                            confirmUrl + if (confirmKey.isBlank()) {
                                "\nNo API key (keyless LAN server)"
                            } else {
                                "\nThis replaces your saved server and API key"
                            }
                        )
                    },
                    confirmButton = {
                        androidx.wear.compose.material3.Button(onClick = {
                            setupConfirm = null
                            settingsVM.saveServerUrl(confirmUrl)
                            settingsVM.saveApiKey(confirmKey)
                            android.widget.Toast.makeText(
                                appContext,
                                "Paired with server",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }) {
                            androidx.wear.compose.material3.Text("Pair")
                        }
                    },
                    dismissButton = {
                        androidx.wear.compose.material3.Button(onClick = { setupConfirm = null }) {
                            androidx.wear.compose.material3.Text("Cancel")
                        }
                    },
                )
            }
            AppScaffold(
                timeText = timeText,
                modifier = modifier
            ) {
                // ---- Persistent mini-player shell ----
                // The compact pill floats above Hub navigation (the four-tab
                // shell and every open sub-screen), and hides on the surfaces
                // that own the bottom of the screen (Player/Queue/Volume/
                // Settings/Storage/Dashboard). Its reserve is injected through
                // a CompositionLocal so every screen's
                // `rememberWearsicListContentPadding()` lifts its last row above the
                // pill without per-screen changes.
                val currentDestination by navController.currentBackStackEntryAsState()
                Box(modifier = Modifier.fillMaxSize()) {
                    // Flagship redesign applies to every destination except the
                    // Now Playing screen (which is restored to WearsicTheme below).
                    com.wearsic.app.ui.theme.FlagshipTheme(
                        light = false,
                        grey = glossyGrey,
                        mono = monoBw,
                        textColor = textColor?.let { Color(it) },
                    ) {
                    SwipeDismissableNavHost(
                            navController = navController,
                            startDestination = Screen.Hub.route
                        ) {
                            // 0. Hub — Home / Library / Search / Mix tabs + section rail.
                            // Its state is collected INSIDE this destination, so a
                            // library refresh never recomposes the other screens.
                            composable(Screen.Hub.route) {
                                val accountState by playerViewModel.accountViewModel.uiState.collectAsStateWithLifecycle()
                                val showNewForYou by settingsVM.showNewForYou.collectAsStateWithLifecycle()
                                // Account picks age slowly; refresh once per return
                                // to the foreground (throttled in the ViewModel).
                                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                                    playerViewModel.accountViewModel.refreshIfStale()
                                }
                                val recentTracks by libraryVM.recentTracks.collectAsStateWithLifecycle()
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val playlistsState by libraryVM.playlistsState.collectAsStateWithLifecycle()
                                val playlistDetailState by libraryVM.playlistDetailState.collectAsStateWithLifecycle()
                                val albumsState by libraryVM.albumsState.collectAsStateWithLifecycle()
                                val artistsState by libraryVM.artistsState.collectAsStateWithLifecycle()
                                val recommendationsState by libraryVM.recommendationsState.collectAsStateWithLifecycle()
                                val searchState by libraryVM.searchState.collectAsStateWithLifecycle()
                                val radioState by libraryVM.radioState.collectAsStateWithLifecycle()
                                val serverReachable by libraryVM.serverReachable.collectAsStateWithLifecycle()
                                val failoverServerName by libraryVM.failoverServerName.collectAsStateWithLifecycle()
                                val offlineDownloads by downloadsVM.completedTracks.collectAsStateWithLifecycle()

                                // ── True offline status ─────────────────────
                                // Network-level watch (Wi-Fi off ⇒ instantly
                                // offline) + a periodic server probe while the
                                // Hub is visible, so the status can never go
                                // stale while the user just watches it.
                                val appContext = LocalContext.current
                                val offlineState = remember(appContext) {
                                    com.wearsic.app.ui.util.OfflineState(appContext)
                                }
                                // Unregister the ConnectivityManager callback when
                                // this composition leaves — previously it leaked
                                // (and multiplied) for the life of the process.
                                DisposableEffect(offlineState) {
                                    onDispose { offlineState.close() }
                                }
                                val hasInternet by offlineState.hasInternet.collectAsStateWithLifecycle()
                                val serverUrl by settingsVM.serverUrl.collectAsStateWithLifecycle()
                                var serverUp by remember { mutableStateOf(true) }
                                // Probe ONLY while the Hub is actually resumed. This loop used to run
                                // whenever the Hub was merely COMPOSED — which
                                // on a watch means ambient mode and screen-off,
                                // i.e. for hours of every session, waking the
                                // WiFi radio every 20s for a status nobody was
                                // looking at. `collectAsStateWithLifecycle`
                                // covers the flow reads above; this covers the
                                // manual delay loop, which nothing else guards.
                                val hubActive by rememberCompositionActive()
                                LaunchedEffect(hubActive, hasInternet, serverUrl) {
                                    if (hasInternet == false) {
                                        serverUp = false
                                        return@LaunchedEffect
                                    }
                                    if (hubActive == false) {
                                        return@LaunchedEffect
                                    }
                                    while (true) {
                                        val healthy = libraryVM.isServerHealthy()
                                        serverUp = healthy
                                        // Back off on an unreachable server: a
                                        // switched-off phone must not have the
                                        // watch re-probe it every 20s forever on
                                        // a dead link.
                                        delay(
                                            if (healthy) SERVER_PROBE_INTERVAL_MS
                                            else SERVER_PROBE_BACKOFF_MS
                                        )
                                    }
                                }
                                val offlineReason = when {
                                    hasInternet == false -> "network"
                                    !serverUp -> "server"
                                    else -> null
                                }

                                WearsicHubScreen(
                                    playbackState = stablePlaybackState,
                                    currentTrackId = stablePlaybackState.currentTrack.id.takeIf { it.isNotBlank() },
                                    recentTracks = recentTracks,
                                    favoritesState = favoritesState,
                                    playlistsState = playlistsState,
                                    playlistDetailState = playlistDetailState,
                                    albumsState = albumsState,
                                    artistsState = artistsState,
                                    recommendationsState = recommendationsState,
                                    searchState = searchState,
                                    radioState = radioState,
                                    serverReachable = serverReachable,
                                    failoverServerName = failoverServerName,
                                    offlineReason = offlineReason,
                                    offlineDownloads = offlineDownloads,
                                    onRefreshPicks = { libraryVM.refreshRecommendations() },
                                    onLoadMoreRecommendations = { libraryVM.loadMoreRecommendations() },
                                    showNewForYou = showNewForYou,
                                    favoriteTrackIds = remember(favoritesState.tracks, accountState.likedTracks) {
                                        (favoritesState.tracks.map { it.id } + accountState.likedTracks.map { it.id }).toSet()
                                    },
                                    onPlay = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onPlayFavorites = {
                                        playerViewModel.playTracksFromList(favoritesState.tracks, 0)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onShuffleFavorites = { selected ->
                                        playerViewModel.playTracksShuffled(selected)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onStartRadio = {
                                        playerViewModel.startRadio()
                                    },
                                    onQueueTrack = { playerViewModel.queueTrack(it) },
                                    onToggleFavoriteTrack = { playerViewModel.toggleFavoriteFor(it) },
                                    onStartDownload = { downloadsVM.startDownload(it) },
                                    onOpenPlayer = { navController.navigate(Screen.Player.route) },
                                    onOpenSearch = { navController.navigate(Screen.Search.route) },
                                    onOpenLibrary = { navController.navigate(Screen.Library.route) },
                                    onOpenMood = { mood ->
                                        playerViewModel.startMood(mood.id)
                                        navController.navigate(Screen.MadeForYou.route)
                                    },
                                    onOpenDownloads = { navController.navigate(Screen.Downloads.route) },
                                    onOpenPlaylists = { navController.navigate(Screen.Playlists.route) },
                                    onOpenAlbums = { navController.navigate(Screen.Albums.route) },
                                    onOpenFavorites = { navController.navigate(Screen.Favorites.route) },
                                    onOpenArtists = { navController.navigate(Screen.Artists.route) },
                                    onOpenRecommendations = {
                                        libraryVM.ensureRecommendations()
                                        navController.navigate(Screen.MadeForYou.route)
                                    },
                                    onOpenSettings = { navController.navigate(Screen.Settings.route) },
                                    onRefreshLibrary = { libraryVM.refreshLibrary() },
                                    onRefreshFavorites = { libraryVM.refreshFavorites() },
                                    onRefreshArtists = { libraryVM.refreshArtists() },
                                    onRefreshRecommendations = { libraryVM.refreshRecommendations() },
                                    onSearchQueryChanged = { libraryVM.onSearchTextChanged(it) },
                                    onSearchQuerySubmitted = { libraryVM.search(it) },
                                    onLoadMoreResults = { libraryVM.loadMoreResults() },
                                    searchPlaylists = playlistsState.playlists,
                                    onCreatePlaylistAndAdd = { name, track ->
                                        libraryVM.createPlaylistAndAdd(name, track)
                                    },
                                    onAddTrackToPlaylist = { playlistId, track ->
                                        libraryVM.addToPlaylist(playlistId, track)
                                    },
                                    onAlbumQueryChanged = { libraryVM.searchAlbums(it) },
                                    onOpenAlbum = { id, name ->
                                        navController.navigate(Screen.PlaylistDetail.createRoute(id, name))
                                    },
                                    onPlayArtist = { group, index ->
                                        playerViewModel.playTracksFromList(group.songs, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onPlayTrackWithRelated = { track ->
                                        playerViewModel.playTrackWithRelatedQueue(track)
                                        navController.navigate(Screen.Player.route)
                                    }
                                )
                            }

                            // 1. Library Screen
                            composable(Screen.Library.route) {
                                val recentTracks by libraryVM.recentTracks.collectAsStateWithLifecycle()
                                val mostPlayedTracks by libraryVM.mostPlayedTracks.collectAsStateWithLifecycle()
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val serverReachable by libraryVM.serverReachable.collectAsStateWithLifecycle()
                                val failoverServerName by libraryVM.failoverServerName.collectAsStateWithLifecycle()
                                val offlineDownloads by downloadsVM.completedTracks.collectAsStateWithLifecycle()

                                LibraryScreen(
                                    playbackState = stablePlaybackState,
                                    recentTracks = recentTracks,
                                    mostPlayed = mostPlayedTracks,
                                    onPlayRecentTrack = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    isServerReachable = serverReachable,
                                    failoverServerName = failoverServerName,
                                    offlineDownloads = offlineDownloads,
                                    onPlayOfflineTrack = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onNavigateToSearch = {
                                        navController.navigate(Screen.Search.route)
                                    },
                                    onNavigateToDownloads = {
                                        navController.navigate(Screen.Downloads.route)
                                    },
                                    onNavigateToPlaylists = {
                                        navController.navigate(Screen.Playlists.route)
                                    },
                                    onNavigateToAlbums = {
                                        navController.navigate(Screen.Albums.route)
                                    },
                                    onNavigateToFavorites = {
                                        navController.navigate(Screen.Favorites.route)
                                    },
                                    onNavigateToLikedSongs = {
                                        // Liked songs ride the existing playlist screen.
                                        navController.navigate(
                                            Screen.PlaylistDetail.createRoute("account:liked", "Liked songs")
                                        )
                                    },
                                    onShuffleFavorites = {
                                        playerViewModel.playTracksShuffled(favoritesState.tracks)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onNavigateToArtists = {
                                        navController.navigate(Screen.Artists.route)
                                    },
                                    onNavigateToRecommendations = {
                                        navController.navigate(Screen.MadeForYou.route)
                                    },
                                    onNavigateToSettings = {
                                        navController.navigate(Screen.Settings.route)
                                    },
                                    onNavigateToPlayer = {
                                        navController.navigate(Screen.Player.route)
                                    }
                                )
                            }

                            // Recommendations ("Made for you") — taste-ranked, server-side.
                            composable(Screen.MadeForYou.route) {
                                val recommendationsState by libraryVM.recommendationsState.collectAsStateWithLifecycle()
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val recentTracks by libraryVM.recentTracks.collectAsStateWithLifecycle()
                                val radioState by libraryVM.radioState.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState.collectAsStateWithLifecycle()
                                MixScreen(
                                    recommendationsState = recommendationsState,
                                    favorites = favoritesState.tracks,
                                    recentTracks = recentTracks,
                                    radioState = radioState,
                                    onPlay = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onStartRadio = { playerViewModel.startRadio() },
                                    onNavigateToSearch = { navController.navigate(Screen.Search.route) },
                                    onShuffleFavorites = {
                                        playerViewModel.playTracksShuffled(favoritesState.tracks)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onRefreshRecommendations = { libraryVM.refreshRecommendations() },
                                    onLoadMoreRecommendations = { libraryVM.loadMoreRecommendations() },
                                    accountMixes = accountState.mixes,
                                    mixesLoading = accountState.loading,
                                    onLoadMoreMixes = {
                                        playerViewModel.accountViewModel.loadMoreMixes()
                                    },
                                    onOpenMix = { mixId ->
                                        // Album-style: open the track list first.
                                        navController.navigate(
                                            Screen.PlaylistDetail.createRoute("account-mix:$mixId", "Mix")
                                        )
                                    }
                                )
                            }

                            // 2. Search Screen (API-connected music discovery)
                            composable(Screen.Search.route) {
                                val searchState by libraryVM.searchState.collectAsStateWithLifecycle()
                                val albumsState by libraryVM.albumsState.collectAsStateWithLifecycle()
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val playlistsState by libraryVM.playlistsState.collectAsStateWithLifecycle()
                                val serverReachable by libraryVM.serverReachable.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState.collectAsStateWithLifecycle()
                                val favoriteTrackIds = remember(favoritesState.tracks, accountState.likedTracks) {
                                    (favoritesState.tracks.map { it.id } + accountState.likedTracks.map { it.id }).toSet()
                                }

                                SearchScreen(
                                    searchState = searchState,
                                    isOffline = !serverReachable,
                                    onQuerySelected = { query ->
                                        libraryVM.search(query)
                                    },
                                    onSearchTextChanged = { text ->
                                        libraryVM.onSearchTextChanged(text)
                                    },
                                    onTrackSelected = { track ->
                                        playerViewModel.playTrackWithRelatedQueue(track)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onDownloadTrack = { track ->
                                        downloadsVM.startDownload(track)
                                    },
                                    onAddToQueue = { track ->
                                        playerViewModel.queueTrack(track)
                                    },
                                    onToggleFavorite = { track ->
                                        playerViewModel.toggleFavoriteFor(track)
                                    },
                                    favoriteTrackIds = favoriteTrackIds,
                                    playlists = playlistsState.playlists,
                                    onCreatePlaylistAndAdd = { name, track ->
                                        libraryVM.createPlaylistAndAdd(name, track)
                                    },
                                    onLoadMore = {
                                        libraryVM.loadMoreResults()
                                    },
                                    albumResults = albumsState.albums,
                                    isSearchingAlbums = albumsState.isLoading,
                                    onSearchAlbums = { query -> libraryVM.searchAlbums(query) },
                                    onOpenAlbum = { album ->
                                        navController.navigate(Screen.PlaylistDetail.createRoute(album.id, album.name))
                                    },
                                    onAddToPlaylist = { playlistId, track ->
                                        libraryVM.addToPlaylist(playlistId, track)
                                    }
                                )
                            }

                            // 3. Player Screen (Connected to real Media3 Playback + Offline awareness)
                            composable(Screen.Player.route) {
                                val livePlaybackState by playbackVM.uiState.collectAsStateWithLifecycle()
                                val lyricsState by playerViewModel.lyricsState.collectAsStateWithLifecycle()
                                val equalizerModeForPlayer by settingsVM.equalizerMode.collectAsStateWithLifecycle()
                                val downloads by downloadsVM.allDownloads.collectAsStateWithLifecycle()

                                val currentTrackDownload = remember(downloads, livePlaybackState.currentTrack.id) {
                                    downloads.find { it.trackId == livePlaybackState.currentTrack.id }
                                }
                                val isCurrentTrackDownloaded = currentTrackDownload?.isCompleted() == true
                                val isCurrentTrackDownloading =
                                    currentTrackDownload?.downloadState == DownloadState.DOWNLOADING.name ||
                                        currentTrackDownload?.downloadState == DownloadState.QUEUED.name
                                val currentTrackDownloadProgress = currentTrackDownload?.progress ?: 0

                                LaunchedEffect(livePlaybackState.currentTrack.id) {
                                    libraryVM.prewarmAlbum(livePlaybackState.currentTrack)
                                }
                                com.wearsic.app.ui.theme.WearsicTheme(
                                    accent = effectiveAccent,
                                    dynamic = dynamicColorEnabled,
                                ) {
                                // FlagshipTheme now pins the shell to violet;
                                // Now Playing keeps its original artwork /
                                // user accent exactly as before.
                                CompositionLocalProvider(LocalWearsicAccent provides effectiveAccent) {
                                PlayerScreen(
                                    playbackState = livePlaybackState,
                                    onTogglePlayPause = {
                                        playbackVM.togglePlayPause()
                                    },
                                    onSkipNext = {
                                        playbackVM.skipToNext()
                                    },
                                    onSkipPrevious = {
                                        playbackVM.skipToPrevious()
                                    },
                                    onSeekForward = {
                                        playbackVM.seekForward()
                                    },
                                    onSeekBack = {
                                        playbackVM.seekBack()
                                    },
                                    onSeekTo = { positionMs ->
                                        playbackVM.seekTo(positionMs)
                                    },
                                    onToggleFavorite = {
                                        playerViewModel.toggleFavorite()
                                    },
                                    onNavigateToVolume = {
                                        navController.navigate(Screen.Volume.route)
                                    },
                                    onOpenEqualizer = {
                                        navController.navigate(Screen.Equalizer.route)
                                    },
                                    equalizerMode = equalizerModeForPlayer,
                                    onNavigateToQueue = {
                                        navController.navigate(Screen.Queue.route)
                                    },
                                    onDownloadTrack = { track ->
                                        downloadsVM.startDownload(track)
                                    },
                                    isDownloaded = isCurrentTrackDownloaded,
                                    isDownloading = isCurrentTrackDownloading,
                                    downloadProgress = currentTrackDownloadProgress,
                                    initialArtworkColors = artworkColors,
                                    onArtworkColor = { colors ->
                                        artworkColors = colors
                                        if (colors.fromArtwork) {
                                            settingsVM.setLastArtworkAccent(colors.accent.toArgb())
                                        }
                                    },
                                    onSaveArtworkAccent = { color ->
                                        settingsVM.setUserAccentColor(color.toArgb())
                                    },
                                    onOpenAlbum = { track ->
                                        libraryVM.openAlbumForTrack(track) { album ->
                                            if (album != null) {
                                                navController.navigate(
                                                    Screen.PlaylistDetail.createRoute(album.id, album.name)
                                                )
                                            }
                                        }
                                    },
                                    lyricsState = lyricsState,
                                    onRequestLyrics = {
                                        playerViewModel.lyricsViewModel.ensureLyrics(livePlaybackState.currentTrack)
                                    },
                                    onRetryLyrics = {
                                        playerViewModel.lyricsViewModel.retry(livePlaybackState.currentTrack)
                                    },
                                    onTranslateLyrics = {
                                        playerViewModel.lyricsViewModel.toggleEnglishTranslation()
                                    }
                                )
                                }
                                }
                            }

                            // 3a. Statistics (plays, top artists, weekly digest)
                            composable(Screen.Stats.route) {
                                val stats by playerViewModel.statsState.collectAsStateWithLifecycle()
                                LaunchedEffect(Unit) { playerViewModel.statsViewModel.refresh() }
                                StatsScreen(stats = stats)
                            }

                            // 3b. Equalizer & loudness
                            composable(Screen.Equalizer.route) {
                                val equalizerMode by settingsVM.equalizerMode.collectAsStateWithLifecycle()
                                val loudnessEnabled by settingsVM.loudnessNormalization.collectAsStateWithLifecycle()
                                EqualizerScreen(
                                    mode = equalizerMode,
                                    onModeSelected = { settingsVM.setEqualizerMode(it) },
                                    loudnessEnabled = loudnessEnabled,
                                    onLoudnessToggled = { settingsVM.setLoudnessNormalization(it) },
                                )
                            }

                            // 4. Volume & Output Screen
                            composable(Screen.Volume.route) {
                                val sleepRemainingMs by playerViewModel.sleepRemainingMs.collectAsStateWithLifecycle()
                                val sleepSetMinutes by playerViewModel.sleepSetMinutes.collectAsStateWithLifecycle()
                                val crossfadeMs by settingsVM.crossfadeMs.collectAsStateWithLifecycle()

                                VolumeScreen(
                                    currentOutputDevice = stablePlaybackState.outputDeviceName,
                                    sleepRemainingMs = sleepRemainingMs,
                                    sleepSetMinutes = sleepSetMinutes,
                                    crossfadeMs = crossfadeMs,
                                    onSleepTimerSet = { minutes ->
                                        playerViewModel.setSleepTimer(minutes)
                                    },
                                    onCrossfadeMsChanged = { ms ->
                                        settingsVM.setCrossfadeMs(ms)
                                    },
                                    onOutputDeviceChanged = {
                                        playbackVM.refreshOutputDevice()
                                    }
                                )
                            }

                            // 5. Settings Screen (Persistent Server URL, Cache & Downloads Management)
                            composable(Screen.Settings.route) {
                                val serverUrl by settingsVM.serverUrl.collectAsStateWithLifecycle()
                                val connectionTestState by settingsVM.connectionTestState.collectAsStateWithLifecycle()
                                val apiKey by settingsVM.apiKey.collectAsStateWithLifecycle()
                                val autoCacheEnabled by settingsVM.autoCacheEnabled.collectAsStateWithLifecycle()
                                val offlineLimit by settingsVM.offlineLimit.collectAsStateWithLifecycle()
                                val lyricsDownloadMode by settingsVM.lyricsDownloadMode.collectAsStateWithLifecycle()
                                val searchSuggestionsEnabled by settingsVM.searchSuggestionsEnabled.collectAsStateWithLifecycle()
                                val serverProfiles by settingsVM.serverProfiles.collectAsStateWithLifecycle()
                                val startupHealth by settingsVM.startupHealth.collectAsStateWithLifecycle()
                                val appUpdateState by settingsVM.appUpdateState.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState.collectAsStateWithLifecycle()
                                val shareListeningEnabled by settingsVM.shareListening.collectAsStateWithLifecycle()
                                val showNewForYouEnabled by settingsVM.showNewForYou.collectAsStateWithLifecycle()
                                val spatialEnabled by settingsVM.spatialEnabled.collectAsStateWithLifecycle()
                                val spatialRotationMs by settingsVM.spatialRotationMs.collectAsStateWithLifecycle()
                                val equalizerMode by settingsVM.equalizerMode.collectAsStateWithLifecycle()

                                // Check once per Settings visit. The server
                                // caches its GitHub lookup; a download that is
                                // already running is left alone.
                                LaunchedEffect(Unit) {
                                    settingsVM.checkForAppUpdate()
                                }

                                SettingsScreen(
                                    serverUrl = serverUrl,
                                    connectionTestState = connectionTestState,
                                    onServerUrlChanged = { newUrl ->
                                        settingsVM.saveServerUrl(newUrl)
                                    },
                                    onTestConnection = { urlToTest ->
                                        settingsVM.testConnection(urlToTest)
                                    },
                                    apiKey = apiKey,
                                    onApiKeyChanged = { key ->
                                        settingsVM.saveApiKey(key)
                                    },
                                    onOpenStorage = {
                                        downloadsVM.refreshStorageStats()
                                        navController.navigate(Screen.Storage.route)
                                    },
                                    onOpenServerDashboard = {
                                        navController.navigate(Screen.ServerDashboard.route)
                                    },
                                    dynamicColorEnabled = dynamicColorEnabled,
                                    onDynamicColorToggled = { enabled ->
                                        settingsVM.setDynamicColorEnabled(enabled)
                                    },
                                    userAccentArgb = userAccent,
                                    onUserAccentSelected = { argb ->
                                        settingsVM.setUserAccentColor(argb)
                                    },
                                    textColorArgb = textColor,
                                    onTextColorSelected = { argb ->
                                        settingsVM.setTextColor(argb)
                                    },
                                    rotaryDirectionInverted = rotaryDirectionInverted,
                                    onRotaryDirectionToggled = { inverted ->
                                        settingsVM.setRotaryDirectionInverted(inverted)
                                    },
                                    lyricsDownloadMode = lyricsDownloadMode,
                                    onLyricsDownloadModeChanged = { mode ->
                                        settingsVM.setLyricsDownloadMode(mode)
                                    },
                                    searchSuggestionsEnabled = searchSuggestionsEnabled,
                                    onSearchSuggestionsToggled = { enabled ->
                                        settingsVM.setSearchSuggestionsEnabled(enabled)
                                    },
                                    profiles = serverProfiles,
                                    onSaveProfile = { name ->
                                        settingsVM.addCurrentAsProfile(name)
                                    },
                                    onApplyProfile = { profile ->
                                        settingsVM.applyProfile(profile)
                                    },
                                    onRemoveProfile = { id ->
                                        settingsVM.removeProfile(id)
                                    },
                                    autoCacheEnabled = autoCacheEnabled,
                                    onAutoCacheToggled = { enabled ->
                                        settingsVM.setAutoCacheEnabled(enabled)
                                    },
                                    offlineLimitSongs = offlineLimit,
                                    onOfflineLimitChanged = { limit ->
                                        settingsVM.saveOfflineLimit(limit)
                                    },
                                    onClearDownloads = {
                                        downloadsVM.clearAllDownloads()
                                    },
                                    appUpdateState = appUpdateState,
                                    onCheckAppUpdate = { settingsVM.checkForAppUpdate() },
                                    onDownloadAppUpdate = { settingsVM.downloadAppUpdate() },
                                    onInstallAppUpdate = { settingsVM.installAppUpdate() },
                                    startupHealth = startupHealth,
                                    accountStatus = accountState.status,
                                    onOpenAccount = {
                                        navController.navigate(Screen.Account.route)
                                    },
                                    shareListeningEnabled = shareListeningEnabled,
                                    showNewForYouEnabled = showNewForYouEnabled,
                                    onShowNewForYouToggled = { settingsVM.setShowNewForYou(it) },
                                    glossyGreySurfaces = glossyGrey,
                                    onGlossyGreyToggled = { settingsVM.setGlossyGrey(it) },
                                    monoBw = monoBw,
                                    onMonoToggled = { settingsVM.setMonoBw(it) },
                                    liquidGlassEnabled = liquidGlassEnabled,
                                    onLiquidGlassToggled = { settingsVM.setLiquidGlass(it) },
                                    allowPublicHttp = allowPublicHttp,
                                    onAllowPublicHttpToggled = { settingsVM.setAllowPublicHttp(it) },
                                    onShareListeningToggled = { settingsVM.setShareListening(it) },
                                    spatialEnabled = spatialEnabled,
                                    onSpatialToggled = { settingsVM.setSpatialEnabled(it) },
                                    equalizerMode = equalizerMode,
                                    onOpenEqualizer = {
                                        navController.navigate(Screen.Equalizer.route)
                                    },
                                    onOpenStats = {
                                        navController.navigate(Screen.Stats.route)
                                    },
                                    spatialRotationMs = spatialRotationMs,
                                    onSpatialRotationChanged = { settingsVM.setSpatialRotationMs(it) }
                                )
                            }

                            // 6. Queue Screen (Up-next list with jump-to & remove)
                            composable(Screen.Queue.route) {
                                val radioState by libraryVM.radioState.collectAsStateWithLifecycle()
                                QueueScreen(
                                    playbackState = stablePlaybackState,
                                    onPlayItem = { index ->
                                        playbackVM.seekToQueueItem(index)
                                    },
                                    onRemoveItem = { index ->
                                        playbackVM.removeFromQueue(index)
                                    },
                                    onMoveItem = { from, to ->
                                        playbackVM.moveQueueItem(from, to)
                                    },
                                    onClearQueue = {
                                        playbackVM.clearQueue()
                                    },
                                    shuffleEnabled = stablePlaybackState.shuffleEnabled,
                                    repeatMode = stablePlaybackState.repeatMode,
                                    onToggleShuffle = { playbackVM.toggleShuffle() },
                                    onCycleRepeat = { playbackVM.cycleRepeatMode() },
                                    radioState = radioState,
                                    onStartRadio = { playerViewModel.startRadioAndPlay() }
                                )
                            }

                            // 7. Downloads Screen (Full offline playback and download queue management)
                            composable(Screen.Downloads.route) {
                                val downloads by downloadsVM.allDownloads.collectAsStateWithLifecycle()
                                DownloadsScreen(
                                    downloads = downloads,
                                    onPlayTrack = { track ->
                                        playerViewModel.playTrack(track)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onDeleteDownload = { trackId ->
                                        downloadsVM.deleteDownload(trackId)
                                    },
                                    onCancelDownload = { trackId ->
                                        downloadsVM.cancelDownload(trackId)
                                    },
                                    onRetryDownload = { track ->
                                        downloadsVM.retryDownload(track)
                                    },
                                    onClearAllDownloads = {
                                        downloadsVM.clearAllDownloads()
                                    },
                                    onPlayAll = { tracks ->
                                        playerViewModel.playTracksFromList(tracks, 0)
                                        navController.navigate(Screen.Player.route)
                                    }
                                )
                            }

                            // Storage stats
                            composable(Screen.Storage.route) {
                                val storageStats by downloadsVM.storageStats.collectAsStateWithLifecycle()
                                StorageStatsContent(
                                    autoCount = storageStats.autoCount,
                                    autoMb = storageStats.autoMb,
                                    manualCount = storageStats.manualCount,
                                    manualMb = storageStats.manualMb,
                                    onClearAutoCached = { downloadsVM.clearAutoCachedDownloads() }
                                )
                            }

                            // Server engine dashboard: live /health + /ready
                            composable(Screen.ServerDashboard.route) {
                                val dashboardState by settingsVM.serverDashboard.collectAsStateWithLifecycle()
                                LaunchedEffect(Unit) {
                                    settingsVM.refreshServerDashboard()
                                }
                                ServerDashboardScreen(
                                    state = dashboardState,
                                    onRefresh = { settingsVM.refreshServerDashboard() }
                                )
                            }

                            // Playlists & Favorites hub
                            composable(Screen.Playlists.route) {
                                val playlistsState by libraryVM.playlistsState.collectAsStateWithLifecycle()
                                PlaylistsScreen(
                                    playlistsState = playlistsState,
                                    onRefresh = {
                                        libraryVM.refreshLibrary()
                                    },
                                    onNavigateToFavorites = {
                                        navController.navigate(Screen.Favorites.route)
                                    },
                                    onOpenPlaylist = { playlist ->
                                        navController.navigate(Screen.PlaylistDetail.createRoute(playlist.id, playlist.name))
                                    },
                                    onCreatePlaylist = { name ->
                                        libraryVM.createPlaylistAndAdd(name, null)
                                    },
                                    onRemovePlaylist = { id ->
                                        libraryVM.removePlaylist(id)
                                    }
                                )
                            }

                            // Favorites track list — unified: local favorites
                            // plus the YouTube liked songs they map to.
                            composable(Screen.Favorites.route) {
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState
                                    .collectAsStateWithLifecycle()
                                val playlistsState by libraryVM.playlistsState.collectAsStateWithLifecycle()
                                val downloads by downloadsVM.allDownloads.collectAsStateWithLifecycle()
                                val downloadedTrackIds = remember(downloads) {
                                    downloads.filter { it.isCompleted() }.mapTo(HashSet()) { it.trackId }
                                }
                                val mergedFavorites = remember(favoritesState, accountState.likedTracks) {
                                    favoritesState.copy(
                                        tracks = (favoritesState.tracks + accountState.likedTracks)
                                            .distinctBy { it.id }
                                    )
                                }

                                FavoritesScreen(
                                    favoritesState = mergedFavorites,
                                    onRefresh = {
                                        libraryVM.refreshFavorites()
                                    },
                                    onPlayTrack = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onDownloadTrack = { track ->
                                        downloadsVM.startDownload(track)
                                    },
                                    onQueue = { track ->
                                        playerViewModel.queueTrack(track)
                                    },
                                    onRemoveFavorite = { trackId ->
                                        playerViewModel.removeFavoriteEverywhere(trackId)
                                    },
                                    playlists = playlistsState.playlists,
                                    onCreatePlaylistAndAdd = { name, track ->
                                        libraryVM.createPlaylistAndAdd(name, track)
                                    },
                                    onAddToPlaylist = { playlistId, track ->
                                        libraryVM.addToPlaylist(playlistId, track)
                                    },
                                    downloadedTrackIds = downloadedTrackIds,
                                    onPlayAll = { tracks ->
                                        playerViewModel.playTracksFromList(tracks, 0)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onShuffleAll = { tracks ->
                                        playerViewModel.playTracksShuffled(tracks)
                                        navController.navigate(Screen.Player.route)
                                    }
                                )
                            }

                            // YouTube Music account: connection state + liked/home.
                            composable(Screen.Account.route) {
                                val accountState by playerViewModel.accountViewModel.uiState.collectAsStateWithLifecycle()
                                val spatialEnabled by settingsVM.spatialEnabled.collectAsStateWithLifecycle()
                                val spatialRotationMs by settingsVM.spatialRotationMs.collectAsStateWithLifecycle()
                                val downloads by downloadsVM.allDownloads.collectAsStateWithLifecycle()
                                val downloadedTrackIds = remember(downloads) {
                                    downloads.filter { it.isCompleted() }.mapTo(HashSet()) { it.trackId }
                                }
                                AccountScreen(
                                    state = accountState,
                                    onRefresh = { playerViewModel.accountViewModel.refresh() },
                                    onSignOut = { playerViewModel.accountViewModel.signOut() }
                                )
                            }


                            // Playlist detail track list
                            composable(Screen.PlaylistDetail.route) { backStackEntry ->
                                val playlistId = backStackEntry.arguments?.getString("id") ?: ""
                                val playlistName = backStackEntry.arguments?.getString("name") ?: "Playlist"
                                val detailState by libraryVM.playlistDetailState.collectAsStateWithLifecycle()
                                val favoritesState by libraryVM.favoritesState.collectAsStateWithLifecycle()
                                val playlistsState by libraryVM.playlistsState.collectAsStateWithLifecycle()
                                val downloads by downloadsVM.allDownloads.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState
                                    .collectAsStateWithLifecycle()
                                val favoriteTrackIds = remember(favoritesState.tracks, accountState.likedTracks) {
                                    (favoritesState.tracks.map { it.id } + accountState.likedTracks.map { it.id }).toSet()
                                }
                                val downloadedTrackIds = remember(downloads) {
                                    downloads.filter { it.isCompleted() }.mapTo(HashSet()) { it.trackId }
                                }

                                PlaylistDetailScreen(
                                    playlistId = playlistId,
                                    playlistName = playlistName,
                                    detailState = detailState,
                                    onLoadTracks = { id ->
                                        libraryVM.loadPlaylistTracks(id)
                                    },
                                    onPlayTrack = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onDownloadTrack = { track ->
                                        downloadsVM.startDownload(track)
                                    },
                                    onQueue = { track ->
                                        playerViewModel.queueTrack(track)
                                    },
                                    onToggleFavorite = { track ->
                                        playerViewModel.toggleFavoriteFor(track)
                                    },
                                    favoriteTrackIds = favoriteTrackIds,
                                    onRemoveTrack = { id, trackId ->
                                        if (id.startsWith("account:") || id.startsWith("account-")) {
                                            // Two-way: removing from an account
                                            // playlist writes back to YouTube.
                                            playerViewModel.accountViewModel.editPlaylist(
                                                id, "remove", listOf(trackId)
                                            ) { ok ->
                                                if (ok) libraryVM.loadPlaylistTracks(id, forceRefresh = true)
                                            }
                                        } else {
                                            libraryVM.removeTrackFromPlaylist(id, trackId)
                                        }
                                    },
                                    playlists = playlistsState.playlists + accountState.playlists.map {
                                        Playlist(
                                            id = "account-playlist:${it.id}",
                                            name = it.title,
                                            thumbnailUrl = it.thumbnailUrl
                                        )
                                    },
                                    onCreatePlaylistAndAdd = { name, track ->
                                        libraryVM.createPlaylistAndAdd(name, track)
                                    },
                                    onAddToPlaylist = { playlistId, track ->
                                        if (playlistId.startsWith("account-")) {
                                            playerViewModel.accountViewModel.editPlaylist(
                                                playlistId, "add", listOf(track.id)
                                            )
                                        } else {
                                            libraryVM.addToPlaylist(playlistId, track)
                                        }
                                    },
                                    downloadedTrackIds = downloadedTrackIds,
                                    onDownloadAllTracks = { tracks ->
                                        downloadsVM.startDownloadBatch(tracks)
                                    },
                                    // The auto "Liked Music" playlist (VLLM) is not a
                                    // removable library item.
                                    libraryActionLabel = if (
                                        playlistId.startsWith("account-playlist:") &&
                                        playlistId != "account-playlist:VLLM"
                                    ) {
                                        "Remove from library"
                                    } else {
                                        null
                                    },
                                    onLibraryAction = if (
                                        playlistId.startsWith("account-playlist:") &&
                                        playlistId != "account-playlist:VLLM"
                                    ) {
                                        {
                                            playerViewModel.accountViewModel.setLibrary(
                                                "remove", "playlist",
                                                playlistId.removePrefix("account-playlist:")
                                            )
                                            navController.popBackStack()
                                        }
                                    } else {
                                        null
                                    }
                                )
                            }

                            // Albums (search + open as queue)
                            composable(Screen.Albums.route) {
                                val albumsState by libraryVM.albumsState.collectAsStateWithLifecycle()
                                LaunchedEffect(Unit) {
                                    libraryVM.refreshRecommendedAlbums()
                                }
                                AlbumsScreen(
                                    albumsState = albumsState,
                                    onQueryChanged = { query ->
                                        libraryVM.searchAlbums(query)
                                    },
                                    onOpenAlbum = { album ->
                                        navController.navigate(Screen.PlaylistDetail.createRoute(album.id, album.name))
                                    }
                                )
                            }

                            // Artists (local grouping + YouTube Music account)
                            composable(Screen.Artists.route) {
                                val artistsState by libraryVM.artistsState.collectAsStateWithLifecycle()
                                val accountState by playerViewModel.accountViewModel.uiState
                                    .collectAsStateWithLifecycle()
                                ArtistsScreen(
                                    artistsState = artistsState,
                                    onRefresh = { libraryVM.refreshArtists() },
                                    onPlayArtistSongs = { group, index ->
                                        playerViewModel.playTracksFromList(group.songs, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    accountArtists = accountState.artists,
                                    onOpenAccountArtist = { artist ->
                                        navController.navigate(
                                            Screen.ArtistDetail.createRoute(artist.id, artist.name)
                                        )
                                    },
                                    onOpenRealArtist = if (accountState.status?.connected == true) {
                                        { id, name ->
                                            navController.navigate(
                                                Screen.ArtistDetail.createRoute(id, name)
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onSearchArtist = { name ->
                                        navController.navigate(
                                            Screen.ArtistDetail.createRoute(name, name)
                                        )
                                    }
                                )
                            }

                            // Real YouTube Music artist catalog: portrait + all songs.
                            composable(Screen.ArtistDetail.route) { backStackEntry ->
                                val artistId = backStackEntry.arguments?.getString("id") ?: ""
                                val artistName = backStackEntry.arguments?.getString("name") ?: "Artist"
                                val accountState by playerViewModel.accountViewModel.uiState
                                    .collectAsStateWithLifecycle()
                                ArtistDetailScreen(
                                    artistId = artistId,
                                    artistName = artistName,
                                    detail = accountState.artistDetail,
                                    isLoading = accountState.artistLoading,
                                    errorMessage = accountState.artistError,
                                    onLoad = { playerViewModel.accountViewModel.loadArtist(it) },
                                    onPlayTrack = { tracks, index ->
                                        playerViewModel.playTracksFromList(tracks, index)
                                        navController.navigate(Screen.Player.route)
                                    },
                                    onOpenAlbum = { id, name ->
                                        // Album ids are YouTube browse ids:
                                        // read them through the account
                                        // browse route, not the local DB.
                                        navController.navigate(
                                            Screen.PlaylistDetail.createRoute("account-album:$id", name)
                                        )
                                    },
                                    onUnsubscribe = {
                                        playerViewModel.accountViewModel.setLibrary(
                                            "remove", "artist", artistId
                                        )
                                        navController.popBackStack()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
