package com.wearsic.app.ui.viewmodel

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.WearsicApp
import com.wearsic.app.data.WearsicPreferencesRepository
import com.wearsic.app.media.crossfade.CrossfadeLengths
import com.wearsic.app.model.WearsicError
import com.wearsic.app.network.model.ConnectionTestState
import com.wearsic.app.network.model.ReadyResponseDto
import com.wearsic.app.network.model.ServerHealthDto
import com.wearsic.app.util.Validation
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One probe of the server's live state, rendered by the Engine Dashboard:
 * `/health` (status, engine version, extraction health, update staging) and
 * `/ready` (can it serve music right now).
 */
data class ServerDashboardState(
    val loading: Boolean = false,
    val health: ServerHealthDto? = null,
    val ready: ReadyResponseDto? = null,
    val error: String? = null,
    val latencyMs: Long? = null,
    val checkedAtMillis: Long = 0L
)

/**
 * ViewModel responsible for application settings and configuration.
 * Handles server URL, API key, preferences, and connection testing.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    /** Shared with every other screen — see LibraryViewModel's note. */
    private val container = (application as? WearsicApp)?.container
        ?: com.wearsic.app.di.AppContainer.shared(application)
    private val preferencesRepository = container.preferencesRepository
    private val musicRepository = container.musicRepository
    private val appUpdateManager = container.appUpdateManager

    val serverUrl: StateFlow<String> = preferencesRepository.serverUrlFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WearsicPreferencesRepository.DEFAULT_SERVER_URL)

    val apiKey: StateFlow<String> = preferencesRepository.apiKeyFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val autoCacheEnabled: StateFlow<Boolean> = preferencesRepository.autoCacheEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val offlineLimit: StateFlow<Int> = preferencesRepository.offlineLimitFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WearsicPreferencesRepository.DEFAULT_OFFLINE_LIMIT)

    /**
     * Tears down this manually-constructed ViewModel's scope when the owning
     * player ViewModel is cleared (the framework never calls onCleared here).
     */
    fun release() {
        viewModelScope.cancel()
    }

    /** Crossfade window between queue tracks, in ms; OFF keeps the plain hand-off. */
    val crossfadeMs: StateFlow<Long> = preferencesRepository.crossfadeMsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CrossfadeLengths.DEFAULT_MS)

    /** Opt-in dynamic accent: theme the app from the current track's artwork. */
    val dynamicColorEnabled: StateFlow<Boolean> = preferencesRepository.dynamicColorFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** User-picked app accent (ARGB) or null for the default lavender. */
    val userAccent: StateFlow<Int?> = preferencesRepository.userAccentFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Last dynamic artwork accent (ARGB), used to seed cold-open theme. */
    val lastArtworkAccent: StateFlow<Int?> = preferencesRepository.lastArtworkAccentFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun setLastArtworkAccent(argb: Int) {
        viewModelScope.launch {
            preferencesRepository.setLastArtworkAccent(argb)
        }
    }

    /** Live search suggestions while typing (opt-out). */
    val searchSuggestionsEnabled: StateFlow<Boolean> = preferencesRepository.searchSuggestionsEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** Equalizer sound mode (applied live by the media service). */
    val equalizerMode: StateFlow<com.wearsic.app.media.audio.EqualizerMode> =
        preferencesRepository.equalizerModeFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.wearsic.app.media.audio.EqualizerMode.OFF)

    fun setEqualizerMode(mode: com.wearsic.app.media.audio.EqualizerMode) {
        viewModelScope.launch { preferencesRepository.setEqualizerMode(mode) }
    }

    /** EBU R128 loudness normalization toggle (per-track gain to −14 LUFS). */
    val loudnessNormalization: StateFlow<Boolean> = preferencesRepository.loudnessNormalizationFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setLoudnessNormalization(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setLoudnessNormalizationEnabled(enabled) }
    }

    /** Spatial-effect toggle + turn duration (mirrored into the audio thread). */
    val spatialEnabled: StateFlow<Boolean> = preferencesRepository.spatialEnabledFlow
        .onEach { com.wearsic.app.media.audio.SpatialEffectSettings.enabled = it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val spatialRotationMs: StateFlow<Int> = preferencesRepository.spatialRotationMsFlow
        .onEach { com.wearsic.app.media.audio.SpatialEffectSettings.rotationMs = it.toLong() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 8000)

    /** Opt-in: report listened songs to YouTube Music for personalization. */
    val shareListening: StateFlow<Boolean> = preferencesRepository.shareListeningFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setShareListening(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setShareListening(enabled) }
    }

    /** Whether the Home "New for you" shelf is shown. */
    val showNewForYou: StateFlow<Boolean> = preferencesRepository.showNewForYouFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setShowNewForYou(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowNewForYou(enabled) }
    }

    /** Black canvas + glossy grey cards (Google-app dark) instead of violet obsidian. */
    val glossyGrey: StateFlow<Boolean> = preferencesRepository.glossyGreyFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setGlossyGrey(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setGlossyGrey(enabled) }
    }

    /** Complete black & white: pure-black surfaces, white text/accents. */
    val monoBw: StateFlow<Boolean> = preferencesRepository.monoBwFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setMonoBw(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setMonoBw(enabled) }
    }

    /** Liquid-glass material on dialogs/sheets/pills (on by default). */
    val liquidGlass: StateFlow<Boolean> = preferencesRepository.liquidGlassFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setLiquidGlass(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setLiquidGlass(enabled) }
    }

    /** Opt-in: plain HTTP to public hosts (own port-forwarded server). */
    val allowPublicHttp: StateFlow<Boolean> = preferencesRepository.allowPublicHttpFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setAllowPublicHttp(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setAllowPublicHttp(enabled) }
    }

    fun setSpatialEnabled(enabled: Boolean) {
        com.wearsic.app.media.audio.SpatialEffectSettings.enabled = enabled
        viewModelScope.launch { preferencesRepository.setSpatialEnabledByUser(enabled) }
    }

    fun setSpatialRotationMs(ms: Int) {
        com.wearsic.app.media.audio.SpatialEffectSettings.rotationMs = ms.toLong()
        viewModelScope.launch { preferencesRepository.setSpatialRotationMs(ms) }
    }

    /**
     * Bezel/crown scroll direction. Standard (false) matches every built-in
     * Wear app; the user can flip it in Settings — the direction is a wrist
     * preference that cannot be verified over adb.
     */
    val rotaryDirectionInverted: StateFlow<Boolean> = preferencesRepository.rotaryDirectionInvertedFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setRotaryDirectionInverted(inverted: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setRotaryDirectionInverted(inverted)
        }
    }

    /**
     * When lyrics are saved to the on-watch cache: OFF (never — the update
     * default), WITH_DOWNLOADS (fetch on download completion), ALWAYS (also
     * on any lyrics-screen open). See WearsicPreferencesRepository consts.
     */
    val lyricsDownloadMode: StateFlow<Int> = preferencesRepository.lyricsDownloadModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WearsicPreferencesRepository.DEFAULT_LYRICS_DOWNLOAD_MODE)

    fun setLyricsDownloadMode(mode: Int) {
        viewModelScope.launch {
            preferencesRepository.setLyricsDownloadMode(mode)
        }
    }

    /** Saved server profiles; the active one matches [serverUrl] + [apiKey]. */
    val serverProfiles: StateFlow<List<com.wearsic.app.data.ServerProfile>> =
        preferencesRepository.serverProfilesFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Outcome of a wrist-initiated pairing request / the last applied push. */
    private val _watchPairStatus = MutableStateFlow<String?>(null)
    val watchPairStatus: StateFlow<String?> = _watchPairStatus.asStateFlow()

    /**
     * Asks the phone for its server address + key over the Wear OS Data
     * Layer. The phone answers automatically; the answer arrives in
     * [PairingMessageService] and is surfaced in [watchPairStatus] via
     * [com.wearsic.app.data.PairingEvents].
     */
    fun pairWithPhone() {
        _watchPairStatus.value = "Asking your phone…"
        viewModelScope.launch {
            val result = com.wearsic.app.data.PairRequestClient.request(getApplication())
            _watchPairStatus.value = if (result.sentTo > 0) {
                "Request sent to ${result.names.joinToString()} — applying…"
            } else {
                result.error ?: "No phone answered"
            }
        }
    }

    init {
        viewModelScope.launch {
            com.wearsic.app.data.PairingEvents.status.collect { message ->
                if (message != null) _watchPairStatus.value = message
            }
        }
        // `wearsic pair` may have run while this process was already alive
        // (a watch app is rarely killed). The app-start import only covers
        // cold starts; importing on Settings entry covers warm ones, so the
        // user who opens Settings sees the values they just paired.
        viewModelScope.launch {
            runCatching {
                com.wearsic.app.data.PairingImporter.importIfPresent(
                    getApplication<Application>().applicationContext
                )
            }
        }
    }

    // ============================================================================
    // Connection Testing
    // ============================================================================

    private val _connectionTestState = MutableStateFlow<ConnectionTestState>(ConnectionTestState.Idle)
    val connectionTestState: StateFlow<ConnectionTestState> = _connectionTestState.asStateFlow()

    private var testJob: Job? = null

    fun testConnection(targetUrl: String) {
        testJob?.cancel()
        // Set synchronously: the UI reacts on the tap itself, and a URL
        // commit landing while the test is in flight (see saveServerUrl)
        // deliberately leaves this state alone.
        _connectionTestState.value = ConnectionTestState.Testing
        testJob = viewModelScope.launch {
            val result = musicRepository.testServerConnection(targetUrl)
            // A newer tap replaced this job — never publish a stale result.
            if (isActive) _connectionTestState.value = result
        }
    }

    // ============================================================================
    // Server URL Management
    // ============================================================================

    fun saveServerUrl(url: String) {
        viewModelScope.launch {
            preferencesRepository.saveServerUrl(url)
            // A changed URL invalidates a PREVIOUS test result — but never
            // stomp a test that is running right now: the user may have
            // pressed "Test Connection" at the same moment the field
            // committed, and the result is still on its way.
            if (_connectionTestState.value !is ConnectionTestState.Testing) {
                _connectionTestState.value = ConnectionTestState.Idle
            }
        }
    }

    // ============================================================================
    // API Key Management
    // ============================================================================

    fun saveApiKey(key: String) {
        viewModelScope.launch {
            musicRepository.saveApiKey(key)
        }
    }

    // ============================================================================
    // Auto-Cache Settings
    // ============================================================================

    fun setAutoCacheEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAutoCacheEnabled(enabled)
        }
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setDynamicColorEnabled(enabled)
        }
    }

    fun setUserAccentColor(argb: Int?) {
        viewModelScope.launch {
            preferencesRepository.setUserAccentColor(argb)
            // Picking a FIXED colour (catalog pick or a saved artwork
            // accent) means "use this colour": turn the dynamic override
            // off, otherwise artwork kept replacing the user's pick on
            // every track/open and the chosen theme never stuck.
            // The Artwork(auto) sentinel keeps dynamic behaviour.
            if (argb != null && argb != com.wearsic.app.ui.theme.ARTWORK_ACCENT_AUTO) {
                preferencesRepository.setDynamicColorEnabled(false)
            }
        }
    }

    /** User-picked text colour (ARGB) or null for the default off-white. */
    val textColor: StateFlow<Int?> = preferencesRepository.textColorFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun setTextColor(argb: Int?) {
        viewModelScope.launch {
            preferencesRepository.setTextColor(argb)
        }
    }

    fun setSearchSuggestionsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setSearchSuggestionsEnabled(enabled)
        }
    }

    // ============================================================================
    // Server Profiles
    // ============================================================================

    /** Saves the CURRENT url/key pair as a named profile. */
    fun addCurrentAsProfile(name: String) {
        val cleanName = name.trim()
        if (cleanName.isBlank()) return
        val currentUrl = sanitizeProfileUrl(serverUrl.value)
        if (currentUrl.isBlank()) return
        viewModelScope.launch {
            preferencesRepository.saveProfile(
                com.wearsic.app.data.ServerProfile(
                    id = preferencesRepository.newProfileId(),
                    name = cleanName,
                    url = currentUrl,
                    apiKey = apiKey.value
                )
            )
        }
    }

    /** Switches the watch to [profile] (URL + key + connection-test reset). */
    fun applyProfile(profile: com.wearsic.app.data.ServerProfile) {
        viewModelScope.launch {
            // Public HTTPS hosts (Cloudflare Workers, Vercel, …) must never
            // carry a stray ":port" — strip it on apply so even profiles saved
            // by an older build paste cleanly.
            val cleanUrl = sanitizeProfileUrl(profile.url)
            if (cleanUrl != serverUrl.value) {
                preferencesRepository.saveServerUrl(cleanUrl)
            }
            if (profile.apiKey != apiKey.value) {
                musicRepository.saveApiKey(profile.apiKey)
            }
        }
    }

    /**
     * Drops an explicit port from public HTTPS endpoints that use standard
     * 443 (Workers / Pages / Vercel / Netlify / Render / Railway / Fly).
     * Local LAN servers (http, or private hosts) keep their explicit port.
     */
    private fun sanitizeProfileUrl(url: String): String {
        if (url.isBlank()) return url
        return try {
            val uri = java.net.URI(url)
            if (uri.scheme?.lowercase() == "https" && uri.port > 0) {
                val host = uri.host.orEmpty()
                val publicHost = listOf(
                    "workers.dev", "pages.dev", "vercel.app", "netlify.app",
                    "onrender.com", "railway.app", "fly.dev", "herokuapp.com"
                ).any { host.equals(it, ignoreCase = true) || host.endsWith(".$it", ignoreCase = true) }
                if (publicHost) {
                    val path = uri.rawPath.orEmpty()
                    val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                    "https://$host$path$query"
                } else url
            } else url
        } catch (_: Exception) {
            url
        }
    }

    fun removeProfile(id: String) {
        viewModelScope.launch {
            preferencesRepository.deleteProfile(id)
        }
    }

    fun saveOfflineLimit(limitSongs: Int) {
        val clamped = limitSongs.coerceIn(5, 200)
        viewModelScope.launch {
            preferencesRepository.saveOfflineLimit(clamped)
        }
    }

    /**
     * The running playback service reads this preference straight from
     * DataStore, so saving is the whole job — no command has to reach the
     * media session for the next transition to pick it up.
     */
    fun setCrossfadeMs(ms: Long) {
        viewModelScope.launch {
            preferencesRepository.saveCrossfadeMs(ms)
        }
    }

    // ============================================================================
    // Playlist Visibility
    // ============================================================================

    val hiddenPlaylists: StateFlow<Set<String>> = preferencesRepository.hiddenPlaylistsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun toggleHiddenPlaylist(id: String) {
        viewModelScope.launch {
            preferencesRepository.toggleHiddenPlaylist(id)
        }
    }

    // ============================================================================
    // Validation Helpers
    // ============================================================================

    fun validateServerUrl(url: String): Boolean {
        return Validation.hasValidScheme(url)
    }

    fun validateApiKey(key: String): Boolean {
        return Validation.validateApiKey(key).isSuccess
    }

    // ============================================================================
    // Engine Dashboard (live /health + /ready)
    // ============================================================================

    private val _serverDashboard = MutableStateFlow(ServerDashboardState())
    val serverDashboard: StateFlow<ServerDashboardState> = _serverDashboard.asStateFlow()

    private var dashboardJob: Job? = null

    /**
     * Probes /health, then /ready, and publishes one snapshot. Cancels any
     * in-flight probe so a rapid tap on Refresh cannot interleave two results.
     */
    fun refreshServerDashboard() {
        dashboardJob?.cancel()
        dashboardJob = viewModelScope.launch {
            _serverDashboard.value = _serverDashboard.value.copy(loading = true, error = null)
            val url = musicRepository.getServerUrl()
            if (Validation.validateServerUrl(url).isFailure) {
                _serverDashboard.value = ServerDashboardState(
                    error = "Server URL not set — add it in Settings first"
                )
                return@launch
            }

            val startedAt = SystemClock.elapsedRealtime()
            val healthResult = musicRepository.probeServerHealth(url)
            val latency = SystemClock.elapsedRealtime() - startedAt

            healthResult.fold(
                onSuccess = { health ->
                    // /ready is best-effort: a server that predates the
                    // endpoint (or hiccups on it) still gets a useful card.
                    val ready = musicRepository.probeServerReadiness(url).getOrNull()
                    _serverDashboard.value = ServerDashboardState(
                        loading = false,
                        health = health,
                        ready = ready,
                        latencyMs = latency,
                        checkedAtMillis = System.currentTimeMillis()
                    )
                },
                onFailure = { error ->
                    val message = (error as? WearsicError)?.getDisplayMessage()
                        ?: error.message ?: "Could not reach server"
                    _serverDashboard.value = ServerDashboardState(
                        loading = false,
                        error = message,
                        latencyMs = latency,
                        checkedAtMillis = System.currentTimeMillis()
                    )
                }
            )
        }
    }

    // ============================================================================
    // In-app APK updates
    // ============================================================================

    /**
     * State of the watch-app self-update row in Settings. The manager keeps
     * downloading even if the user leaves the screen; this flow is simply a
     * view of it.
     */
    val appUpdateState = appUpdateManager.state

    fun checkForAppUpdate() {
        viewModelScope.launch {
            appUpdateManager.check(musicRepository.getServerUrl())
        }
    }

    fun downloadAppUpdate() {
        viewModelScope.launch {
            appUpdateManager.download(musicRepository.getServerUrl())
        }
    }

    fun installAppUpdate() {
        appUpdateManager.install()
    }

    // ============================================================================
    // Startup Health
    // ============================================================================

    private val _startupHealth = MutableStateFlow("")
    val startupHealth: StateFlow<String> = _startupHealth.asStateFlow()

    init {
        viewModelScope.launch {
            // lastStartupSummary reads the whole startup journal + up to a
            // 64 KB crash log — disk IO on a watch. Its own KDoc says
            // "read on a background thread"; route it through Dispatchers.IO
            // so the first Settings open doesn't pay that on the main thread.
            _startupHealth.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.wearsic.app.StartupDiagnostics.lastStartupSummary(application.applicationContext)
            }
        }
    }
}

