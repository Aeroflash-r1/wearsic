package com.wearsic.app.media

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.wearsic.app.StartupDiagnostics
import com.wearsic.app.data.ListeningHistoryReporter
import com.wearsic.app.model.PlaybackUiState
import com.wearsic.app.model.Track
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class WearsicPlaybackController(
    private val context: Context,
    /**
     * Connect to the media session at startup. Startup-recovery mode (the
     * previous process died during cold start) defers this until the first
     * playback action so a wedged/broken session can never again hold the UI
     * hostage on the opening screen; playback commands reconnect on demand.
     */
    private val eagerConnect: Boolean = true,
    /**
     * Opt-in listening-history delivery, fed from this controller's own
     * process-lifetime scope in [init]. Null in tests / non-app wiring.
     */
    private val listeningHistoryReporter: ListeningHistoryReporter? = null,
    private val shareListeningFlow: Flow<Boolean>? = null,
) {

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Set by [release] and cleared by the next [connect] (which revives the
     * scope/history feed). Release used to be terminal: the process-wide
     * controller could never be torn down without also killing every future
     * use in this process — which is why nothing ever released it, and the
     * process (with its connected MediaController) lingered forever after
     * the UI went away, until the OEM freezer froze it in cached-empty
     * state and relaunch attached the activity to that frozen process:
     * splash screen forever, then the launch timed out and closed.
     */
    @Volatile
    private var released = false

    /** False between MainActivity.onStop and onStart (see [onUiHidden]). */
    @Volatile
    private var uiVisible = true
    private var idleReleaseJob: Job? = null
    private var historyFeedJob: Job? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var positionUpdateJob: Job? = null
    private var pendingPlay: Pair<List<Track>, Int>? = null

    /**
     * A play/pause tap that arrived while disconnected (idle-released
     * controller, or reconnecting). Flushed in connect() right after the
     * saved-queue restore, before pendingPlay/tile ops. A second tap while
     * still pending cancels it (double-toggle = no intent).
     */
    private var pendingTogglePlay = false

    /**
     * Queue appends that arrived while the session was reconnecting with a
     * song still current. Applied to the UI playlist eagerly and flushed to
     * the controller's timeline on connect — never started as a new queue
     * (that used to hijack the playing song when radio was tapped during a
     * reconnect window).
     */
    private val pendingQueueAdds = mutableListOf<Track>()

    /**
     * Tile taps (toggle/next/prev) that arrived while the controller was
     * still connecting. Flushed on connect like [pendingPlay] — without this
     * a tile tap during a cold start was silently dropped: the nav host
     * consumes the held intent 1.5s after first frame, but the connection
     * can legally take up to INITIAL_CONNECTION_TIMEOUT_MS.
     */
    private val pendingTileOps = ArrayDeque<String>()

    private val queuePrefs by lazy {
        context.getSharedPreferences("wearsic_playback_queue", Context.MODE_PRIVATE)
    }
    // Queue snapshot format lives in PlaybackQueueStore (kotlinx-serialization
    // with legacy org.json read fallback); this controller decides WHEN.
    private val queueStore by lazy { PlaybackQueueStore(queuePrefs) }
    private var lastPersistedQueueKey: String? = null
    private var lastPersistedPositionMs: Long = -1L
    private var reconnectAttempts = 0
    private var playbackRetryAttempts = 0
    private var lastPreviousTapTimeMs = 0L
    private var pendingPreviousTap = false
    private var lastTrackIndex = -1
    private var stallWatchdogJob: Job? = null
    private var stallRetries = 0

    /**
     * Last stable playback snapshot (index, id, position, duration) seen
     * while playing. The early-end guard now takes its POSITION from the
     * player's exact PositionInfo; this snapshot is only a duration fallback
     * (keyed by id) and the source for the UI's progress.
     */
    private var lastStable = Quad(-1, "", 0L, 0L)

    /** Item ids already replayed once by the early-end guard (per queue). */
    private val earlyEndRetried = mutableSetOf<String>()

    private data class Quad(val index: Int, val id: String, val pos: Long, val dur: Long)

    /**
     * Queue order before shuffle was enabled — retained so toggling shuffle
     * off can restore the original order instead of leaving the shuffled one.
     */
    private var originalQueueOrder: List<Track> = emptyList()

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val MAX_PLAYBACK_RETRIES = 3
        private const val PREVIOUS_DOUBLE_TAP_WINDOW_MS = 1500L

        /**
         * A buffering player whose position has not moved for this long is
         * wedged (half-open socket, dead CDN connection) rather than merely
         * slow: its own read timeout is 60s, so without this the watch sits
         * silent for a minute. Re-issuing prepare/play opens a fresh request
         * at the same position.
         */
        private const val STALL_TIMEOUT_MS = 25_000L

        /** Bounded so a genuinely dead stream cannot loop forever. */
        private const val MAX_STALL_RETRIES = 2

        /**
         * Bound on how long storage code waits for the session connection
         * outcome. Media3's buildAsync future is documented to occasionally
         * never complete (released session mid-connect, binder stall) —
         * waiting forever on it hung the app on the splash screen.
         */
        private const val INITIAL_CONNECTION_TIMEOUT_MS = 15_000L

        /** Buffer cap for tile taps that arrive while still connecting. */
        private const val MAX_PENDING_TILE_OPS = 4

        /**
         * How long the UI may stay hidden with nothing playing before the
         * controller releases itself (and the media service then stops on
         * last-controller-disconnect). Long enough that a screen-off pause,
         * a notification-peek, or a quick app switch never trips it; short
         * enough that the process is gone before the OEM freezer can grab
         * the still-connected idle process and poison the next launch.
         */
        private const val IDLE_RELEASE_DELAY_MS = 20_000L
    }

    /**
     * Resolved when the controller has either connected to the media session
     * (true — its current track, if any, is then reflected in [uiState]) or
     * definitively failed to connect / was released (false). Storage code uses
     * this to know when playback state is trustworthy before touching files.
     */
    private var initialConnectionKnown = CompletableDeferred<Boolean>()
    private var connectionWatchdogJob: Job? = null
    private var reconnectJob: Job? = null
    private var playbackRetryJob: Job? = null

    /**
     * Suspends until the session connection outcome is known (see
     * [initialConnectionKnown]). On true, [uiState] reflects the real player;
     * on false nothing is (or will be) playing through this controller.
     */
    suspend fun awaitInitialConnection(): Boolean = initialConnectionKnown.await()

    /**
     * Like [awaitInitialConnection] but bounded: resolves within
     * [timeoutMs] or reports "unknown" (false) so callers can never be stuck
     * forever by a wedged session connection.
     */
    suspend fun awaitInitialConnectionOrTimeout(
        timeoutMs: Long = INITIAL_CONNECTION_TIMEOUT_MS
    ): Boolean = try {
        withTimeoutOrNull(timeoutMs) { initialConnectionKnown.await() } ?: false
    } catch (_: Exception) {
        false
    }

    private val _uiState = MutableStateFlow(
        PlaybackUiState(
            playlist = emptyList()
        )
    )
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                // Audio is flowing again: a later network drop gets the full
                // retry budget, and a queued error-retry must not fire on top
                // of the recovered playback.
                playbackRetryAttempts = 0
                playbackRetryJob?.cancel()
                playbackRetryJob = null
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            updateStateFromPlayer(player)
        }

        /**
         * Truncated streams look like clean endings: the CDN stops mid-song
         * (throttle refusal), ExoPlayer sees EOS and happily advances — the
         * "song skips itself halfway" bug. If the item that just ended was
         * still far from its known duration, pull it BACK and replay once
         * (fresh HTTP request; throttle windows are seconds-long) instead
         * of skipping. Second early end falls through to the normal path.
         *
         * Uses [onPositionDiscontinuity]'s OLD PositionInfo instead of the
         * periodic UI snapshot: that snapshot only advances while the player
         * is audibly playing, so with the screen off (doze), during a long
         * buffer, or at a crossfade hand-off it could lag tens of seconds
         * behind. A stale position at a NORMAL song end made this guard pull
         * the finished song back and replay it from 0:00 right after the next
         * one had started ("next song plays 1 second, then the old one
         * restarts"). PositionInfo is exact and reported by the player itself.
         *
         * The finished track always STAYS in the queue (it is never removed):
         * Previous keeps working — a song that just finished is still one
         * double-tap away — and the queue shows the playback history, like
         * other music players. Removing ended tracks made Previous skip to
         * an unrelated/restarted song because the previous item had already
         * vanished from the timeline.
         */
        // PositionInfo.mediaItem is @UnstableApi; the index it reports is
        // stable, and this callback only reads it to recognise the item that
        // just ended.
        @androidx.annotation.OptIn(UnstableApi::class)
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return
            // A new item starts with a fresh stall budget.
            stallRetries = 0
            val controller = mediaController ?: return
            val prevIndex = oldPosition.mediaItemIndex
            val prevId = oldPosition.mediaItem?.mediaId.orEmpty()
            if (prevId.isBlank() || prevIndex < 0 || prevIndex >= controller.mediaItemCount) return
            val prevPos = oldPosition.positionMs.coerceAtLeast(0L)
            // Never "replay" something that barely started: a player hand-off
            // (crossfade swaps the session player) can report the incoming
            // item at 0, and that is not a truncated stream.
            if (prevPos < 5_000L) return
            if (prevId == newPosition.mediaItem?.mediaId.orEmpty()) return
            // Duration: the queue's own metadata when known, else the last
            // snapshot for THE SAME item (a duration never shrinks, so even a
            // stale snapshot is safe as a length source).
            val queueDur = _uiState.value.playlist.getOrNull(prevIndex)?.durationMs ?: 0L
            val snapshotDur = lastStable.takeIf { it.id == prevId }?.dur ?: 0L
            val prevDur = maxOf(queueDur, snapshotDur)

            if (autoTransitionAction(prevDur, prevPos, prevId, earlyEndRetried) != AutoTransitionAction.RETRY_ONCE) return
            controller.seekTo(prevIndex, 0L)
            controller.prepare()
            controller.play()
            _uiState.update {
                it.copy(isBuffering = true, playbackError = null)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Paused (incl. via BT disconnect / media button) while the UI is
            // hidden: re-arm the idle-release check so this process cannot
            // linger connected-and-idle until the OEM freezer freezes it.
            if (!playWhenReady && !uiVisible) scheduleIdleReleaseCheck()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                startPositionTracker()
            } else {
                stopPositionTracker()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val isTransient = error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

            if (isTransient && playbackRetryAttempts < MAX_PLAYBACK_RETRIES) {
                // Tunnel connections drop mid-stream: retry and let ExoPlayer
                // resume from the bytes already held in its memory buffer.
                playbackRetryAttempts++
                val attempt = playbackRetryAttempts
                _uiState.update { it.copy(isBuffering = true) }
                // One retry at a time: cancel any earlier scheduled retry so a
                // burst of errors cannot stack prepare/play calls.
                playbackRetryJob?.cancel()
                playbackRetryJob = scope.launch {
                    delay(1500L * attempt)
                    playbackRetryJob = null
                    val controller = mediaController
                    if (controller != null && controller.mediaItemCount > 0) {
                        controller.prepare()
                        controller.play()
                    }
                }
                return
            }
            playbackRetryAttempts = 0

            _uiState.update { current ->
                current.copy(
                    isPlaying = false,
                    isBuffering = false,
                    playbackError = friendlyPlaybackError(error)
                )
            }
        }
    }

    /**
     * Session-level callbacks live on a separate [MediaController.Listener]:
     * [MediaController.Builder.setListener] is the ONLY way to receive
     * onDisconnected, and MediaController.Listener does not carry the Player
     * callbacks (those stay on the Player.Listener above).
     */
    private val controllerListener = object : MediaController.Listener {
        /**
         * The service can release/recreate its MediaSession at any time
         * (recreateSession on unexpected activation failures). The dead
         * controller's callbacks simply stop and the UI froze on the last
         * state until now: onDisconnected resets and re-connects to the NEW
         * session instead of stranding the player screen forever.
         */
        override fun onDisconnected(controller: MediaController) {
            if (released) return // intentional teardown: never auto-reconnect
            controller.removeListener(playerListener)
            if (mediaController === controller) {
                mediaController = null
                // Treat as a fresh connection cycle, not an exhausted one:
                // the service is expected to come right back.
                reconnectAttempts = 0
                _uiState.update { it.copy(isBuffering = true, playbackError = null) }
                scheduleReconnect()
            }
        }
    }

    /**
     * HTTP-aware error text. A 503/401/403 from /api/stream means YouTube is
     * bot-challenging the server — retrying won't help, but a login cookie
     * usually does. Say THAT instead of a raw error code.
     */
    private fun friendlyPlaybackError(error: PlaybackException): String {
        var cause: Throwable? = error
        while (cause != null) {
            val code = Regex("Response code: (\\d{3})")
                .find(cause.message ?: "")
                ?.groupValues?.get(1)?.toIntOrNull()
            if (code == 503 || code == 401 || code == 403) {
                return "Stream blocked ($code): YouTube is challenging the server. " +
                    "Run `wearsic cookies` on the server, then retry."
            }
            cause = cause.cause
        }
        // Walk the cause chain to the root for a useful diagnostic.
        var deepest: Throwable? = error.cause
        while (deepest?.cause != null) deepest = deepest.cause
        val detail = deepest?.message
            ?: error.cause?.message
            ?: error.message
        return if (!detail.isNullOrBlank()) {
            "Playback error (${error.errorCodeName}): ${detail.substringBefore('\n')}"
        } else {
            "Playback error: ${error.errorCodeName}"
        }
    }

    init {
        // Listening-history feed: lives on this process-wide controller, NOT
        // in a ViewModel. Playback continues in the media service after the
        // UI is gone; a ViewModel-scoped collector died with the UI and
        // history sync silently stopped while music kept playing. The
        // DataStore flow is read directly (no WhileSubscribed StateFlow
        // that resets to false when its last collector leaves).
        startHistoryFeedIfNeeded()

        // Bluetooth/media buttons route through the SAME prev/next logic
        // as the on-screen transport (restart-then-previous double-tap
        // semantics instead of Media3's raw seekToPreviousMediaItem).
        PlaybackCommandBus.previousHandler = { skipToPrevious() }
        PlaybackCommandBus.nextHandler = { skipToNext() }
        PlaybackCommandBus.tileActionHandler = { handleTileAction(it) }
        StartupDiagnostics.log(context, "controller-init (eager=$eagerConnect)")
        if (eagerConnect) {
            initializeController()
        } else {
            // Nothing is (or can be) playing through this controller yet —
            // the old process died with its player. Treat the outcome as
            // known so startup reconciliation can proceed immediately.
            initialConnectionKnown.complete(false)
        }
    }

    private fun startHistoryFeedIfNeeded() {
        if (historyFeedJob?.isActive == true) return
        val reporter = listeningHistoryReporter ?: return
        val shareFlow = shareListeningFlow ?: return
        historyFeedJob = scope.launch(Dispatchers.IO) {
            combine(_uiState, shareFlow) { state, enabled -> state to enabled }
                .collect { (state, enabled) -> reporter.onState(state, enabled) }
        }
    }

    /** Undoes [release]: fresh scope/deferred/feed so a released controller
     *  (idle-released while its process survived) works again on next use —
     *  tile trampoline cold taps and UI relaunch both come through here. */
    private fun reviveAfterRelease() {
        released = false
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        initialConnectionKnown = CompletableDeferred()
        reconnectAttempts = 0
        startHistoryFeedIfNeeded()
    }

    /** True while audio is actually flowing (or wants to be): idle-release
     *  must never tear down under playing/buffering playback. */
    fun hasActivePlayback(): Boolean {
        val controller = mediaController ?: return pendingPlay != null || pendingTogglePlay
        return controller.isPlaying || controller.playWhenReady
    }

    /** MainActivity became visible again: cancel any pending idle release. */
    fun onUiVisible() {
        uiVisible = true
        idleReleaseJob?.cancel()
        idleReleaseJob = null
    }

    /**
     * MainActivity left the foreground (home, crown, screen off). If nothing
     * is playing, release after [IDLE_RELEASE_DELAY_MS] so the process can
     * die instead of being freezer-frozen while still connected — the
     * frozen-process relaunch (splash stuck ~10s, then auto-close) seen on
     * Galaxy Watch. Playing playback is untouched: the check re-reads
     * [hasActivePlayback] at fire time, and a later pause re-arms it via
     * the player listener. Tile-only processes (UI never shown, uiVisible
     * stays true) are never auto-released by this path.
     */
    fun onUiHidden() {
        uiVisible = false
        persistQueueSnapshotIfChanged(true)
        scheduleIdleReleaseCheck()
    }

    private fun scheduleIdleReleaseCheck() {
        if (released) return
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(IDLE_RELEASE_DELAY_MS)
            if (!uiVisible && !released && !hasActivePlayback()) {
                StartupDiagnostics.log(context, "controller-idle-release")
                release()
            }
        }
    }

    fun initializeController() {
        connect()
    }

    private fun connect() {
        if (released) reviveAfterRelease()
        if (mediaController != null || controllerFuture != null) return

        if (android.os.Build.FINGERPRINT == "robolectric" || android.os.Build.HARDWARE == "robolectric") {
            // In Robolectric test environments, Media3 SessionService connection lacks a live OS binder
            initialConnectionKnown.complete(false)
            return
        }

        try {
            val sessionToken = SessionToken(
                context,
                ComponentName(context, WearsicMediaService::class.java)
            )

            StartupDiagnostics.log(context, "controller-connecting")
            val future = MediaController.Builder(context, sessionToken)
                .setListener(controllerListener)
                .buildAsync()
            controllerFuture = future

            // Watchdog: if this future never completes (a real Media3
            // failure mode after a session teardown/stale binder), release it
            // and schedule reconnects instead of leaving the app permanently
            // unconnected with a pending play request. releaseFuture is
            // non-blocking (cancel + getDone paths only) so this is safe on
            // the main thread, and the outcome is journaled for diagnostics.
            connectionWatchdogJob?.cancel()
            connectionWatchdogJob = scope.launch {
                delay(INITIAL_CONNECTION_TIMEOUT_MS)
                if (controllerFuture === future && mediaController == null) {
                    StartupDiagnostics.log(context, "controller-connect-watchdog-timeout")
                    runCatching { MediaController.releaseFuture(future) }
                    if (controllerFuture === future) controllerFuture = null
                    // Mark the initial outcome known (false) only the first
                    // time; after a session teardown the deferred is already
                    // complete and reconnects just restore the controller.
                    initialConnectionKnown.complete(false)
                    scheduleReconnect()
                }
            }

            future.addListener(
                {
                    // Run on the MAIN thread: this callback mutates controller,
                    // scope and UI state that every other path touches on main.
                    // directExecutor ran it on whatever thread completed the
                    // future (binders/Media3 threads) — unsynchronized races.
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (controllerFuture === future) controllerFuture = null
                        if (released) {
                            // release() raced the connection: never adopt (or
                            // leak) a live controller after teardown.
                            runCatching { MediaController.releaseFuture(future) }
                            initialConnectionKnown.complete(false)
                            return@post
                        }
                        try {
                            val controller = future.get()
                            mediaController = controller
                            reconnectAttempts = 0
                            reconnectJob?.cancel()
                            reconnectJob = null
                            controller.addListener(playerListener)
                            updateStateFromPlayer(controller)
                            refreshOutputDevice()
                            restoreSavedQueueIfEmpty(controller)
                            StartupDiagnostics.log(context, "controller-connected")
                            // Flush a play tap buffered while disconnected,
                            // before pendingPlay so a deliberate new queue
                            // (flushed next) still wins if both arrived.
                            if (pendingTogglePlay) {
                                pendingTogglePlay = false
                                togglePlayPause()
                            }
                            // Flush any play request that arrived while connecting
                            pendingPlay?.let { (tracks, startIndex) ->
                                pendingPlay = null
                                playTracks(tracks, startIndex)
                            }
                            // Then flush buffered queue appends (radio etc.) —
                            // after pendingPlay so a deliberate new queue wins.
                            flushPendingQueueAdds(controller)
                            // Replay tile taps that arrived before the connection
                            // was live (same reason as pendingPlay above; each op
                            // runs against the now-connected controller).
                            val drainedOps = synchronized(pendingTileOps) {
                                val drained = pendingTileOps.toList()
                                pendingTileOps.clear()
                                drained
                            }
                            drainedOps.forEach { runTileOp(it) }
                            initialConnectionKnown.complete(true)
                        } catch (e: Exception) {
                            _uiState.update { it.copy(playbackError = "Could not connect to media service") }
                            StartupDiagnostics.log(context, "controller-connect-failed")
                            scheduleReconnect()
                        }
                    }
                },
                MoreExecutors.directExecutor()
            )
        } catch (e: Exception) {
            _uiState.update { it.copy(playbackError = "Media service unavailable in test environment") }
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            // No more attempts: the connection outcome is final (nothing is or
            // will be playing through this controller). Playback commands
            // still reconnect on demand via connect().
            StartupDiagnostics.log(context, "controller-gave-up-after-$reconnectAttempts")
            initialConnectionKnown.complete(false)
            return
        }
        if (released) return
        reconnectAttempts++
        // One reconnect at a time: the watchdog, onDisconnected and a failed
        // attempt could each schedule one, stacking overlapping connect()s.
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(1000L * reconnectAttempts)
            reconnectJob = null
            connect()
        }
    }

    private fun updateStateFromPlayer(player: Player) {
        val currentMediaItem = player.currentMediaItem
        val currentIdx = player.currentMediaItemIndex
        if (currentIdx != lastTrackIndex) {
            lastTrackIndex = currentIdx
            pendingPreviousTap = false
        }
        val isPlaying = player.isPlaying
        val isBuffering = player.playbackState == Player.STATE_BUFFERING
        val currentPos = player.currentPosition.coerceAtLeast(0L)
        // Propagate C.TIME_UNSET for unknown durations instead of flattening
        // it to 0 — the UI renders unknown as "--:--" rather than a fake 0:00.
        val duration = player.duration

        val activePlaylist = _uiState.value.playlist
        val currentTrack = if (currentIdx in activePlaylist.indices) {
            val base = activePlaylist[currentIdx]
            val meta = currentMediaItem?.mediaMetadata
            base.copy(
                title = meta?.title?.toString() ?: base.title,
                artist = meta?.artist?.toString() ?: base.artist,
                artworkUrl = meta?.artworkUri?.toString() ?: base.artworkUrl,
                durationMs = if (duration > 0) duration else base.durationMs,
                isFavorite = _uiState.value.currentTrack.isFavorite.takeIf { it && _uiState.value.currentTrackIndex == currentIdx } ?: base.isFavorite
            )
        } else {
            val meta = currentMediaItem?.mediaMetadata
            if (meta != null && !meta.title.isNullOrBlank()) {
                Track(
                    id = currentMediaItem.mediaId.ifBlank { "current" },
                    title = meta.title.toString(),
                    artist = meta.artist?.toString() ?: "Unknown Artist",
                    album = meta.albumTitle?.toString() ?: "",
                    artworkUrl = meta.artworkUri?.toString(),
                    durationMs = duration
                )
            } else {
                activePlaylist.firstOrNull() ?: Track()
            }
        }

        _uiState.update { current ->
            val next = current.copy(
                currentTrack = currentTrack,
                currentTrackIndex = currentIdx,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                currentPositionMs = currentPos,
                durationMs = duration,
                hasNext = player.hasNextMediaItem(),
                hasPrevious = player.hasPreviousMediaItem()
            )
            // Skip redundant emissions: the player fires many events that do
            // not change observable state. Re-emitting identical state makes
            // every collector recompose, which burns battery on the watch.
            if (next != current) next else current
        }
        // Wedged-buffer watchdog: buffering with a frozen position is not a
        // slow network, it is a dead request. See STALL_TIMEOUT_MS.
        if (isBuffering) armStallWatchdog(currentPos)
        // Snapshot for the early-end guard while genuinely progressing.
        if (isPlaying && currentPos > 0) {
            val id = if (currentIdx in activePlaylist.indices) {
                activePlaylist[currentIdx].id
            } else {
                currentMediaItem?.mediaId.orEmpty()
            }
            lastStable = Quad(currentIdx, id, currentPos, duration)
        }
        persistQueueSnapshotIfChanged()
    }

    /**
     * Persists the current queue (tracks + index + position) so a cold
     * process — e.g. a tile tap after the app was cleared from recents —
     * can restore the session instead of toggling an empty timeline.
     * Writes only when the structural key (queue ids + index + play
     * state) changes, so steady-state playback ticks cost nothing;
     * position rides along on those changes (pause/track change).
     */
    private fun persistQueueSnapshotIfChanged(force: Boolean = false) {
        val state = _uiState.value
        val playlist = state.playlist
        if (playlist.isEmpty()) return
        val key = playlist.joinToString(",") { it.id } + "|" +
            state.currentTrackIndex + "|" + state.isPlaying
        val positionChanged = lastPersistedPositionMs < 0 ||
            kotlin.math.abs(state.currentPositionMs - lastPersistedPositionMs) >= 5_000L
        if (!force && key == lastPersistedQueueKey && !positionChanged) return
        lastPersistedQueueKey = key
        lastPersistedPositionMs = state.currentPositionMs
        queueStore.save(
            tracks = playlist,
            index = state.currentTrackIndex,
            positionMs = state.currentPositionMs,
            isPlaying = state.isPlaying,
        )
    }

    private fun loadSavedQueue(): SavedQueue? = queueStore.load()

    /**
     * Auto-use a downloaded file instead of streaming when one exists for the
     * same track id. Best-effort: any failure keeps the original track.
     */
    private fun resolveTracksToLocalFiles(tracks: List<Track>): List<Track> {
        return try {
            val repo = com.wearsic.app.di.AppContainer.shared(context).downloadRepository
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                tracks.map { t -> repo.getDownloadedTrack(t.id) ?: t }
            }
        } catch (_: Exception) {
            tracks
        }
    }

    /**
     * Cold-connect restore: a fresh session starts with an empty
     * timeline, which makes buffered tile ops (toggle/next/prev)
     * no-ops. Rebuild the persisted queue PAUSED at the saved position;
     * buffered ops replay right after this in connect(), so a cold tile
     * tap then behaves exactly like a warm one.
     */
    private fun restoreSavedQueueIfEmpty(controller: MediaController) {
        if (controller.mediaItemCount > 0) return
        val saved = loadSavedQueue() ?: return
        val index = saved.index.coerceIn(0, saved.tracks.lastIndex)
        val items = WearsicMediaItemFactory.buildMediaItems(saved.tracks)
        controller.setMediaItems(items, index, saved.positionMs)
        controller.prepare()
        if (saved.isPlaying) controller.play()
        lastTrackIndex = index
        _uiState.update { current ->
            current.copy(
                playlist = saved.tracks,
                currentTrackIndex = index,
                currentTrack = saved.tracks[index],
                currentPositionMs = saved.positionMs,
                durationMs = saved.tracks[index].durationMs,
                isPlaying = saved.isPlaying,
                isBuffering = false,
            )
        }
        updateStateFromPlayer(controller)
    }

    /**
     * Arms one watchdog per stall episode. It only acts when the player is
     * STILL buffering at the same position after [STALL_TIMEOUT_MS], so a
     * healthy slow start is untouched; retries are bounded per episode and
     * reset as soon as playback makes progress.
     */
    private fun armStallWatchdog(positionAtArm: Long) {
        if (stallWatchdogJob?.isActive == true) return
        stallWatchdogJob = scope.launch {
            delay(STALL_TIMEOUT_MS)
            val controller = mediaController
            if (controller != null &&
                // playWhenReady: a PAUSED song sitting in BUFFERING must not
                // be resumed by the watchdog.
                controller.playWhenReady &&
                controller.playbackState == Player.STATE_BUFFERING &&
                controller.currentPosition <= positionAtArm + 500L &&
                stallRetries < MAX_STALL_RETRIES
            ) {
                stallRetries++
                StartupDiagnostics.log(
                    context,
                    "playback-stall-retry $stallRetries pos=$positionAtArm",
                )
                controller.prepare()
                controller.play()
            }
            stallWatchdogJob = null
        }
    }

    private fun startPositionTracker() {
        positionUpdateJob?.cancel()
        positionUpdateJob = scope.launch {
            var idleTicks = 0
            var lastEmittedSecond = -1L
            while (isActive) {
                val controller = mediaController
                if (controller != null && controller.isPlaying) {
                    idleTicks = 0
                    val pos = controller.currentPosition.coerceAtLeast(0L)
                    // Real progress: the stall budget is fresh again.
                    if (pos > _uiState.value.currentPositionMs) stallRetries = 0
                    val dur = if (controller.duration > 0) controller.duration else _uiState.value.durationMs
                    // 2s cadence + same-second dedupe: halves recompositions
                    // (3600→1800/hr) and Canvas redraws. 2s steps are invisible
                    // on a 1.2" round screen but let the SoC sleep twice as long.
                    val second = pos / 2000L
                    if (second != lastEmittedSecond) {
                        lastEmittedSecond = second
                        _uiState.update { it.copy(currentPositionMs = pos, durationMs = dur) }
                        persistQueueSnapshotIfChanged()
                    }
                } else {
                    // Not playing (paused/ended): stop ticking entirely to save
                    // battery instead of looping forever.
                    idleTicks++
                    if (idleTicks >= 2) break
                }
                delay(if (uiVisible) 2000L else 5000L) // UI hidden: fewer wakeups, same media-session accuracy
            }
        }
    }

    private fun stopPositionTracker() {
        positionUpdateJob?.cancel()
        positionUpdateJob = null
    }

    fun playTrack(track: Track) {
        val tracks = listOf(track)
        playTracks(tracks, 0)
    }

    fun playTracks(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        // Auto-use a downloaded file instead of streaming when one exists for
        // the same track id (offline playback + battery).
        val resolvedTracks = resolveTracksToLocalFiles(tracks)
        val resolvedStartIndex = startIndex.coerceIn(0, resolvedTracks.lastIndex)
        if (resolvedTracks.isEmpty()) return

        val controller = mediaController
        if (controller == null) {
            // Controller is still connecting — queue the play request instead of
            // silently dropping it. It is flushed in connect() once ready.
            pendingPlay = resolvedTracks to resolvedStartIndex
            connect()
            return
        }
        pendingPlay = null
        playbackRetryAttempts = 0
        playbackRetryJob?.cancel()
        playbackRetryJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        pendingPreviousTap = false
        // Fresh queue, fresh early-end budget.
        earlyEndRetried.clear()
        lastStable = Quad(-1, "", 0L, 0L)
        stallRetries = 0

        // A fresh queue is not shuffled — drop any retained pre-shuffle order.
        originalQueueOrder = emptyList()

        val items = WearsicMediaItemFactory.buildMediaItems(resolvedTracks)
        controller.stop()
        controller.clearMediaItems()
        controller.setMediaItems(items, resolvedStartIndex, 0L)
        controller.repeatMode = Player.REPEAT_MODE_OFF
        controller.prepare()
        controller.play()
        val currentTrack = resolvedTracks.getOrNull(resolvedStartIndex) ?: resolvedTracks.first()
        _uiState.update { current ->
            current.copy(
                currentTrack = currentTrack,
                playlist = resolvedTracks,
                currentTrackIndex = resolvedStartIndex,
                isPlaying = true,
                currentPositionMs = 0L,
                // C.TIME_UNSET is Media3's canonical "unknown duration". A fake
                // value used to leak into progress/seek math and the session.
                durationMs = if (currentTrack.durationMs > 0) currentTrack.durationMs else androidx.media3.common.C.TIME_UNSET,
                playbackError = null
            )
        }
    }

    fun addToQueue(tracks: List<Track>) {
        if (tracks.isEmpty()) return

        val state = _uiState.value
        val controller = mediaController
        when (queueAppendAction(
            controllerConnected = controller != null,
            controllerItemCount = controller?.mediaItemCount ?: 0,
            hasCurrentTrack = state.currentTrack.id.isNotBlank(),
        )) {
            QueueAppendAction.START_PLAYBACK -> {
                // Genuinely idle (no song anywhere): the additions become the
                // queue and start playing. This is the ONLY case where an
                // append may start playback.
                playTracks(tracks, 0)
            }
            QueueAppendAction.BUFFER_FOR_RECONNECT -> {
                // The session is reconnecting while a song is current (screen
                // wake, BT switch, service restart). Buffer the append and
                // flush it on connect — starting the additions here used to
                // HIJACK the playing song (queue radio switched tracks).
                pendingQueueAdds.addAll(tracks)
                _uiState.update { it.copy(playlist = it.playlist + tracks, playbackError = null) }
                connect()
            }
            QueueAppendAction.REBUILD_KEEPING_CURRENT -> {
                // Controller is live but its timeline was lost. Rebuild from
                // the UI queue at the SAME song and position instead of
                // switching to the first added track.
                val base = if (state.playlist.any { it.id == state.currentTrack.id }) {
                    state.playlist
                } else {
                    listOf(state.currentTrack)
                }
                val newPlaylist = base + tracks
                val idx = state.currentTrackIndex.coerceIn(0, newPlaylist.lastIndex)
                controller!!
                controller.setMediaItems(
                    WearsicMediaItemFactory.buildMediaItems(newPlaylist),
                    idx,
                    state.currentPositionMs,
                )
                controller.prepare()
                if (state.isPlaying) controller.play()
                _uiState.update { it.copy(playlist = newPlaylist, playbackError = null) }
            }
            QueueAppendAction.APPEND -> {
                controller!!
                controller.addMediaItems(WearsicMediaItemFactory.buildMediaItems(tracks))
                _uiState.update { current ->
                    current.copy(
                        playlist = current.playlist + tracks,
                        playbackError = null
                    )
                }
            }
        }
    }

    /**
     * Flush appends that arrived while the controller was reconnecting. The
     * UI playlist already contains them (applied eagerly in [addToQueue]),
     * so this only syncs the controller's timeline — never re-updates state
     * and never changes what is playing.
     */
    private fun flushPendingQueueAdds(controller: MediaController) {
        if (pendingQueueAdds.isEmpty()) return
        val drained = pendingQueueAdds.toList()
        pendingQueueAdds.clear()
        val state = _uiState.value
        if (controller.mediaItemCount == 0 && state.playlist.isNotEmpty()) {
            // Timeline lost during the reconnect: restore the full UI queue
            // (which already includes the drained additions) at the current
            // song and position.
            val idx = state.currentTrackIndex.coerceIn(0, state.playlist.lastIndex)
            controller.setMediaItems(
                WearsicMediaItemFactory.buildMediaItems(state.playlist),
                idx,
                state.currentPositionMs,
            )
            controller.prepare()
            if (state.isPlaying) controller.play()
            return
        }
        runCatching {
            controller.addMediaItems(WearsicMediaItemFactory.buildMediaItems(drained))
        }
    }

    fun removeFromQueue(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return

        controller.removeMediaItem(index)
        _uiState.update { current ->
            current.copy(
                playlist = current.playlist.filterIndexed { i, _ -> i != index }
            )
        }
    }

    /**
     * Moves a queue item from [fromIndex] to [toIndex] (both absolute indexes
     * into the visible playlist). The current item keeps playing and the
     * current-track index is recomputed for the shift. A manual edit
     * invalidates any retained pre-shuffle order so shuffle-off restores the
     * original list, not a stale one.
     */
    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val controller = mediaController ?: return
        val list = _uiState.value.playlist
        if (fromIndex == toIndex) return
        if (fromIndex !in list.indices || toIndex !in list.indices) return

        val newList = list.toMutableList()
        val moved = newList.removeAt(fromIndex)
        newList.add(toIndex, moved)

        val oldCurrent = _uiState.value.currentTrackIndex
        val newCurrent = when {
            fromIndex == oldCurrent -> toIndex
            fromIndex < oldCurrent && toIndex >= oldCurrent -> oldCurrent - 1
            fromIndex > oldCurrent && toIndex <= oldCurrent -> oldCurrent + 1
            else -> oldCurrent
        }

        try {
            controller.moveMediaItem(fromIndex, toIndex)
        } catch (_: Exception) {
            return
        }

        if (originalQueueOrder.isNotEmpty()) originalQueueOrder = emptyList()

        _uiState.update {
            it.copy(
                playlist = newList,
                currentTrackIndex = newCurrent
            )
        }
    }

    fun seekToQueueItem(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return

        pendingPreviousTap = false
        controller.seekTo(index, 0L)
        if (controller.playbackState == Player.STATE_IDLE || controller.playbackState == Player.STATE_ENDED) {
            controller.prepare()
        }
        controller.play()
        val queuedTrack = _uiState.value.playlist.getOrNull(index)
        _uiState.update { current ->
            current.copy(
                currentTrack = queuedTrack ?: current.currentTrack,
                currentTrackIndex = index,
                isPlaying = true,
                currentPositionMs = 0L,
                playbackError = null
            )
        }
    }

    /**
     * Hot-swap a QUEUED (not currently playing) http item to its local file.
     * Called when a download/AutoCache completes: prev/next then start
     * instantly from disk — no server re-fetch, no radio wakeup (battery).
     * The playing item is deliberately left alone: replacing it would restart
     * playback from zero. It resolves to the file on the next queue build.
     */
    fun swapQueuedItemToLocalFile(trackId: String, localFilePath: String) {
        if (trackId.isBlank() || localFilePath.isBlank()) return
        val controller = mediaController ?: return
        val state = _uiState.value
        state.playlist.forEachIndexed { index, queued ->
            if (index == state.currentTrackIndex) return@forEachIndexed
            if (index >= controller.mediaItemCount) return@forEachIndexed
            if (queued.id == trackId && !queued.mediaUri.startsWith("/")) {
                val updated = queued.copy(mediaUri = localFilePath)
                try {
                    controller.replaceMediaItem(
                        index,
                        WearsicMediaItemFactory.buildMediaItem(updated)
                    )
                } catch (_: Exception) {
                    return@forEachIndexed
                }
                _uiState.update { current ->
                    current.copy(
                        playlist = current.playlist.mapIndexed { i, t ->
                            if (i == index) updated else t
                        }
                    )
                }
            }
        }
    }

    /**
     * Clear the UPCOMING queue without touching the song that is playing.
     * Keeps the current Media3 item (and its playback position) intact, so
     * clearing the queue while a track plays never stops the music.
     */
    fun clearQueue() {
        val controller = mediaController ?: return
        val state = _uiState.value
        val currentTrack = state.currentTrack
        if (currentTrack.id.isBlank()) {
            // Nothing playing — safe to clear everything.
            controller.stop()
            controller.clearMediaItems()
            _uiState.update {
                it.copy(
                    currentTrack = Track(),
                    playlist = emptyList(),
                    currentTrackIndex = 0,
                    isPlaying = false,
                    isBuffering = false,
                    currentPositionMs = 0L,
                    durationMs = 0L,
                    hasNext = false,
                    hasPrevious = false,
                    playbackError = null
                )
            }
            return
        }
        // Keep only the current track: remove everything after it, then
        // everything before it (which shifts the current item to index 0).
        val count = controller.mediaItemCount
        if (count == 0) {
            // Stale UI state with an empty timeline: nothing to keep. Without
            // this guard coerceIn(0, -1) threw IllegalArgumentException.
            controller.stop()
            controller.clearMediaItems()
            _uiState.update {
                it.copy(
                    currentTrack = Track(),
                    playlist = emptyList(),
                    currentTrackIndex = 0,
                    isPlaying = false,
                    isBuffering = false,
                    currentPositionMs = 0L,
                    durationMs = 0L,
                    hasNext = false,
                    hasPrevious = false,
                    playbackError = null
                )
            }
            return
        }
        val currentIndex = controller.currentMediaItemIndex.coerceIn(0, count - 1)
        if (currentIndex + 1 < count) {
            controller.removeMediaItems(currentIndex + 1, count)
        }
        if (currentIndex > 0) {
            controller.removeMediaItems(0, currentIndex)
        }
        _uiState.update {
            it.copy(
                playlist = listOf(currentTrack),
                currentTrackIndex = 0,
                hasNext = false,
                hasPrevious = false,
                playbackError = null
            )
        }
    }

    fun togglePlayPause() {
        val controller = mediaController
        if (controller == null) {
            // Disconnected/idle-released: buffer the tap and reconnect
            // (connect() revives a released controller) instead of the old
            // silent return that made the play button look dead after
            // swipe-away-from-recents + reopen in the same process.
            pendingTogglePlay = !pendingTogglePlay
            connect()
            return
        }
        if (controller.isPlaying) {
            controller.pause()
        } else {
            // Swipe-away-from-recents stops+clears the player timeline
            // (by design) while the UI still shows the previous song from
            // saved state. prepare()+play() on that EMPTY timeline is a
            // silent no-op — restore the saved queue first so play resumes
            // the song the user sees. restoreSavedQueueIfEmpty only ran at
            // connect time, which never re-fires while still connected.
            if (controller.mediaItemCount == 0) {
                restoreSavedQueueIfEmpty(controller)
                if (controller.mediaItemCount == 0) {
                    // No persisted queue (prefs cleared): fall back to the
                    // in-memory UI playlist so the visible song can play.
                    val state = _uiState.value
                    if (state.playlist.isNotEmpty()) {
                        val index = state.currentTrackIndex.coerceIn(0, state.playlist.lastIndex)
                        controller.setMediaItems(
                            WearsicMediaItemFactory.buildMediaItems(state.playlist),
                            index,
                            state.currentPositionMs,
                        )
                        controller.prepare()
                    }
                }
            }
            if (controller.playbackState == Player.STATE_IDLE || controller.playbackState == Player.STATE_ENDED) {
                controller.prepare()
            }
            controller.play()
        }
    }

    // ============================================================================
    // Tile actions
    // ============================================================================

    /**
     * Tile tap entrypoint. Runs immediately against a live controller;
     * otherwise the op is buffered and replayed when [connect] completes
     * (mirroring [pendingPlay]'s flush) instead of vanishing into a silent
     * no-op. A queued double-toggle collapses into one (two toggles cancel
     * each other out and would undo the user's intent).
     */
    fun handleTileAction(action: String) {
        if (action !in listOf("toggle", "next", "prev")) {
            // Unknown actions are a wiring bug worth seeing in the logs,
            // not a silent return.
            android.util.Log.w("WearsicPlayback", "Unknown tile action: $action")
            return
        }
        if (mediaController != null) {
            runTileOp(action)
            return
        }
        synchronized(pendingTileOps) {
            if (action == "toggle" && pendingTileOps.contains("toggle")) return
            if (pendingTileOps.size >= MAX_PENDING_TILE_OPS) return
            pendingTileOps.addLast(action)
        }
        connect()
    }

    private fun runTileOp(action: String) {
        when (action) {
            "toggle" -> togglePlayPause()
            "next" -> skipToNext()
            "prev" -> skipToPrevious()
        }
    }

    fun skipToNext() {
        mediaController?.let { controller ->
            if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
            } else {
                // End of queue. With repeat-all the player itself wraps
                // around, so this branch only runs with repeat OFF/ONE and
                // the correct behavior is to STOP — not to silently restart
                // the queue from index 0.
                controller.pause()
                controller.seekTo(controller.currentMediaItemIndex, 0L)
                _uiState.update { it.copy(isPlaying = false, currentPositionMs = 0L) }
            }
        }
    }

    fun skipToPrevious() {
        mediaController?.let { controller ->
            val now = SystemClock.uptimeMillis()

            // Second tap within the window: go to the actual previous track.
            if (pendingPreviousTap && now - lastPreviousTapTimeMs < PREVIOUS_DOUBLE_TAP_WINDOW_MS) {
                pendingPreviousTap = false
                if (controller.hasPreviousMediaItem()) {
                    controller.seekToPreviousMediaItem()
                } else {
                    controller.seekTo(0L)
                }
                return
            }

            // First tap: always restart the current song from the beginning and
            // arm the double-tap so a second tap goes to the previous track.
            pendingPreviousTap = true
            lastPreviousTapTimeMs = now
            controller.seekTo(0L)
            _uiState.update { it.copy(currentPositionMs = 0L) }
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.let { controller ->
            // C.TIME_UNSET (unknown duration) must not clamp the target: only
            // clamp against a real, positive duration.
            val maxPos = controller.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            val clamped = positionMs.coerceIn(0L, maxPos)
            if (controller.isCurrentMediaItemSeekable) {
                controller.seekTo(clamped)
            } else {
                // Unseekable progressive stream (e.g. a live transcode with
                // unknown length): a plain seekTo is a silent no-op. Rebuild
                // the SAME queue at the SAME item with the target position —
                // the fresh period opens with Range: bytes=N- which the
                // server honors, so the song resumes from the tapped line.
                val state = _uiState.value
                if (state.playlist.isNotEmpty()) {
                    val wasPlaying = controller.isPlaying
                    val idx = state.currentTrackIndex.coerceIn(0, state.playlist.lastIndex)
                    controller.setMediaItems(
                        WearsicMediaItemFactory.buildMediaItems(state.playlist),
                        idx,
                        clamped,
                    )
                    controller.prepare()
                    if (wasPlaying) controller.play()
                }
            }
            _uiState.update { it.copy(currentPositionMs = clamped) }
        }
    }

    fun seekForward(ms: Long = 5000L) {
        mediaController?.let { controller ->
            val maxPos = controller.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            val newPos = (controller.currentPosition + ms).coerceAtMost(maxPos)
            controller.seekTo(newPos)
            _uiState.update { it.copy(currentPositionMs = newPos) }
        }
    }

    fun seekBack(ms: Long = 5000L) {
        mediaController?.let { controller ->
            val newPos = (controller.currentPosition - ms).coerceAtLeast(0L)
            controller.seekTo(newPos)
            _uiState.update { it.copy(currentPositionMs = newPos) }
        }
    }

    /**
     * SHUFFLE: reorders the upcoming portion of the queue (current song stays
     * first and keeps playing). Toggling off restores the pre-shuffle order.
     */
    fun toggleShuffle() {
        val controller = mediaController ?: return
        val current = _uiState.value
        if (current.playlist.size <= 1) return

        val enabled = !current.shuffleEnabled
        val idx = current.currentTrackIndex.coerceIn(0, current.playlist.lastIndex)
        val currentItem = current.playlist[idx]
        val position = controller.currentPosition
        val wasPlaying = controller.isPlaying

        val newList: List<Track>
        var newIndex: Int
        if (enabled) {
            // Remember the original order so shuffle-off can restore it, and
            // start the shuffled portion AFTER the current track (the current
            // song does not jump around while it is playing).
            originalQueueOrder = current.playlist
            newList = listOf(currentItem) + current.playlist
                .filterIndexed { i, _ -> i != idx }
                .shuffled()
            newIndex = 0
        } else {
            // Restore the retained pre-shuffle order, keeping the current
            // song at its position in playback terms (it becomes the index of
            // its original position, or 0 if the queue changed underneath).
            val restored = originalQueueOrder.ifEmpty { current.playlist }
            newList = restored
            newIndex = restored.indexOfFirst { it.id == currentItem.id }.takeIf { it >= 0 } ?: 0
        }

        val items = WearsicMediaItemFactory.buildMediaItems(newList)
        controller.stop()
        controller.clearMediaItems()
        controller.setMediaItems(items, newIndex, position)
        controller.repeatMode = current.repeatMode
        controller.prepare()
        if (wasPlaying) controller.play()

        _uiState.update {
            it.copy(
                playlist = newList,
                currentTrackIndex = newIndex,
                currentPositionMs = position,
                shuffleEnabled = enabled
            )
        }
    }

    /** REPEAT: cycles OFF -> ALL -> ONE using ExoPlayer modes. */
    fun cycleRepeatMode() {
        val controller = mediaController ?: return
        val next = when (_uiState.value.repeatMode) {
            androidx.media3.common.Player.REPEAT_MODE_OFF -> androidx.media3.common.Player.REPEAT_MODE_ALL
            androidx.media3.common.Player.REPEAT_MODE_ALL -> androidx.media3.common.Player.REPEAT_MODE_ONE
            else -> androidx.media3.common.Player.REPEAT_MODE_OFF
        }
        controller.repeatMode = next
        _uiState.update { it.copy(repeatMode = next) }
    }

    fun setVolumeScale(volume: Float) {
        mediaController?.volume = volume.coerceIn(0f, 1f)
    }

    fun pause() {
        mediaController?.pause()
    }

    fun toggleFavorite() {
        _uiState.update { current ->
            val updatedFavorite = !current.currentTrack.isFavorite
            val updatedTrack = current.currentTrack.copy(isFavorite = updatedFavorite)
            current.copy(currentTrack = updatedTrack)
        }
    }

    fun setCurrentTrackFavorite(isFavorite: Boolean) {
        _uiState.update { current ->
            current.copy(currentTrack = current.currentTrack.copy(isFavorite = isFavorite))
        }
    }

    fun refreshOutputDevice() {
        val output = AudioOutputHelper.getCurrentOutputInfo(context)
        _uiState.update {
            it.copy(
                outputDeviceName = output.name,
                isBluetoothConnected = output.isBluetooth
            )
        }
    }

    fun release() {
        if (released) return
        released = true
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        historyFeedJob?.cancel()
        historyFeedJob = null
        connectionWatchdogJob?.cancel()
        connectionWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        playbackRetryJob?.cancel()
        playbackRetryJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        initialConnectionKnown.complete(false)
        stopPositionTracker()
        // The sleep-timer fade writes straight to the SESSION player's volume,
        // and that player deliberately outlives this controller (it lives in
        // WearsicMediaService). If teardown lands during the fade's last 10 s,
        // the session would stay at e.g. 20% with nothing in the UI explaining
        // why — the Sound screen only drives the system stream volume, so the
        // user could not even see it. Restore full volume on the way out.
        mediaController?.volume = 1f
        try {
            scope.cancel()
        } catch (_: Exception) {}
        val releasing = mediaController
        // Null the field BEFORE release: release() may deliver onDisconnected,
        // and the handler must not see it as "our live controller" and kick a
        // reconnect for a teardown we intentionally performed.
        mediaController = null
        releasing?.removeListener(playerListener)
        releasing?.release()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }
}

/**
 * What an "add to queue" request must do given the connection/timeline
 * state. Pure so unit tests pin the policy without a live MediaController:
 * the cardinal rule is that an append NEVER changes the song that is
 * playing — only a genuinely idle player may start the added tracks.
 */
internal enum class QueueAppendAction {
    /** Live timeline: append after the last item, playback untouched. */
    APPEND,

    /** Reconnecting with a song current: buffer, flush on connect. */
    BUFFER_FOR_RECONNECT,

    /** Live controller, empty timeline, song current: rebuild at the SAME
     *  song and position with the additions behind it. */
    REBUILD_KEEPING_CURRENT,

    /** Nothing playing anywhere: the additions become the queue and play. */
    START_PLAYBACK,
}

internal fun queueAppendAction(
    controllerConnected: Boolean,
    controllerItemCount: Int,
    hasCurrentTrack: Boolean,
): QueueAppendAction = when {
    !controllerConnected && hasCurrentTrack -> QueueAppendAction.BUFFER_FOR_RECONNECT
    !controllerConnected -> QueueAppendAction.START_PLAYBACK
    controllerItemCount == 0 && hasCurrentTrack -> QueueAppendAction.REBUILD_KEEPING_CURRENT
    controllerItemCount == 0 -> QueueAppendAction.START_PLAYBACK
    else -> QueueAppendAction.APPEND
}

/**
 * What an automatic end-of-track transition must do. Pure so unit tests pin
 * the policy without a live MediaController.
 *
 * The finished track NEVER leaves the queue: previous-track navigation stays
 * intact (a song that just ended is still one double-tap away) and the queue
 * keeps its full history. The only decision left is whether the transition
 * hides a TRUNCATED stream (EOS well before the known duration — the CDN
 * stopped mid-song, the "song skips itself halfway" bug) that deserves one
 * replay attempt.
 */
internal enum class AutoTransitionAction {
    /** Normal end (or already-retried truncation): let the next song play. */
    PASS,

    /** Ended far short of its known duration: seek back and replay once. */
    RETRY_ONCE,
}

internal fun autoTransitionAction(
    prevDurMs: Long,
    prevPosMs: Long,
    prevId: String,
    earlyEndRetried: MutableSet<String>,
): AutoTransitionAction {
    // Short tracks are too noisy to judge ("is it truncated or just short?"),
    // and a transition that ended within 15s of its known duration is a
    // genuine finish — never a truncation.
    if (prevDurMs <= 30_000L || prevDurMs - prevPosMs <= 15_000L) {
        return AutoTransitionAction.PASS
    }
    if (!earlyEndRetried.add(prevId)) return AutoTransitionAction.PASS
    return AutoTransitionAction.RETRY_ONCE
}
