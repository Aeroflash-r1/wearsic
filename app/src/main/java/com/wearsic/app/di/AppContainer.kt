package com.wearsic.app.di

import android.content.Context
import com.wearsic.app.data.ListeningHistoryReporter
import com.wearsic.app.data.ServerFailoverCoordinator
import com.wearsic.app.data.WearsicDownloadRepository
import com.wearsic.app.data.WearsicFavoriteRepository
import com.wearsic.app.data.WearsicMusicRepository
import com.wearsic.app.data.WearsicPreferencesRepository
import com.wearsic.app.data.WearsicRecentRepository
import com.wearsic.app.data.lyrics.LyricsStore
import com.wearsic.app.network.WearsicApiClient
import com.wearsic.app.media.WearsicPlaybackController
import com.wearsic.app.network.WearsicHttpApiClient
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

class AppContainer(private val context: Context) {

    companion object {
        @Volatile
        private var sharedInstance: AppContainer? = null

        @Volatile
        private var sharedAppContext: Context? = null

        /**
         * The ONE container process-wide. ViewModels reach the container via
         * `(application as? WearsicApp)?.container` and fall back to this when
         * the Application isn't a WearsicApp (previews, some tests). The
         * fallback used to construct a fresh AppContainer, silently minting a
         * second playback controller / download manager whose state could
         * split-brain from the UI's. Routing every fallback through this
         * singleton (keyed to the application context, replaced if a
         * different app context ever appears) removes that failure mode.
         */
        fun shared(context: Context): AppContainer {
            val appContext = context.applicationContext
            sharedInstance?.takeIf { sharedAppContext === appContext }?.let { return it }
            return synchronized(this) {
                sharedInstance?.takeIf { sharedAppContext === appContext }
                    ?: AppContainer(appContext).also {
                        sharedInstance = it
                        sharedAppContext = appContext
                    }
            }
        }
    }

    /**
     * The single preferences instance for the whole app. DataStore is
     * process-singleton per file, but sharing one repository (instead of each
     * consumer constructing its own) keeps one source of truth and one set of
     * flow subscriptions.
     */
    val preferencesRepository: WearsicPreferencesRepository by lazy { WearsicPreferencesRepository(context) }

    private val apiClient: WearsicApiClient by lazy { WearsicHttpApiClient() }

    val musicRepository by lazy { WearsicMusicRepository(context, preferencesRepository, apiClient) }
    val downloadRepository by lazy { WearsicDownloadRepository(context) }

    /**
     * THE download manager for the process. Ownership/eviction decisions are
     * serialized by this instance's mutex, so there must be exactly one:
     * DownloadsViewModel used to construct its own, whose lock state would
     * race a second manager's (e.g. evicting a file mid-promotion).
     */
    val downloadManager by lazy {
        com.wearsic.app.media.download.WearsicDownloadManager(
            context.applicationContext,
            downloadRepository,
        )
    }
    val recentRepository by lazy { WearsicRecentRepository(context) }
    // Local-first favorites: Room-backed on the watch, with a best-effort
    // server backup push. Shared process-wide like the other repositories.
    val favoriteRepository by lazy { WearsicFavoriteRepository(context, musicRepository) }
    // Offline lyrics cache (Room `lyrics_cache`): filled per the "Lyrics
    // Downloads" setting, read before every network fetch so downloaded
    // songs show lyrics with no server in reach.
    val lyricsStore by lazy { LyricsStore(context) }

    /**
     * The single playback controller for the whole process. Owned here
     * (not by a ViewModel) so the Wear OS tile's trampoline activity can
     * drive playback cold — the exact same instance the UI ViewModel
     * uses, so queue/session/tile state can never split-brain across
     * two controllers. Lives for the process like the repositories.
     */
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Real listening-history delivery (opt-in via the "Listening sync"
     * preference; the server's WEARSIC_SEND_HISTORY is the second gate).
     * Owned here with the other process-wide pieces and handed to the
     * playback controller, which feeds it from its own scope — a
     * ViewModel-scoped feed died when the UI went away while playback
     * continued in the media service.
     */
    val listeningHistoryReporter by lazy {
        ListeningHistoryReporter(
            repository = musicRepository,
            queueFile = File(context.filesDir, "history-events.jsonl"),
            scope = processScope,
        )
    }

    val playbackController by lazy {
        WearsicPlaybackController(
            context,
            eagerConnect = true,
            listeningHistoryReporter = listeningHistoryReporter,
            shareListeningFlow = preferencesRepository.shareListeningFlow,
        )
    }

    /**
     * In-app APK updater. One instance for the process so a download keeps
     * running while the user leaves Settings (the manager owns its scope).
     */
    val appUpdateManager by lazy { com.wearsic.app.update.AppUpdateManager(context) }

    /**
     * Automatic server-profile failover: when the active server is confirmed
     * unreachable, every other saved profile is probed and the first healthy
     * one is activated — the same switch Settings performs by hand.
     *
     * The coordinator holds no scope of its own: LibraryViewModel launches
     * each round on its viewModelScope (which spans screens), and the
     * DataStore/HTTP work inside the lambdas already lands on IO dispatchers.
     */
    val serverFailover: ServerFailoverCoordinator by lazy {
        ServerFailoverCoordinator(
            profilesProvider = { preferencesRepository.serverProfilesFlow.first() },
            currentUrlProvider = { musicRepository.serverUrlFlow.first() },
            // /health is public and secret-free: the probe needs no key, so
            // even an unkeyed profile can be recognized as reachable.
            probe = { url -> musicRepository.probeServerHealth(url).isSuccess },
            // Mirror SettingsViewModel.applyProfile exactly: save only what
            // changed, and push the key through the musicRepository so the
            // shared OkHttp client picks it up in the same validated way.
            activate = { profile ->
                val currentUrl = preferencesRepository.serverUrlFlow.first()
                if (profile.url != currentUrl) {
                    preferencesRepository.saveServerUrl(profile.url)
                }
                val currentKey = preferencesRepository.apiKeyFlow.first()
                if (profile.apiKey != currentKey) {
                    musicRepository.saveApiKey(profile.apiKey)
                }
            },
        )
    }
}
