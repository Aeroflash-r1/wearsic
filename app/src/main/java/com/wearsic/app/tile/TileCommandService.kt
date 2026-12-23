package com.wearsic.app.tile

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.wearsic.app.WearsicApp
import com.wearsic.app.di.AppContainer
import com.wearsic.app.media.PlaybackCommandBus

/**
 * Executes tile transport commands (play/pause/next/prev) from the
 * started-service context the trampoline activity hands off to.
 *
 * Warm (app process alive): the registered bus handler runs the command
 * against the live controller immediately. Cold (process dead): spins
 * up the same [PlaybackViewModel] the UI uses — sharing the process-wide
 * AppContainer controller — which restores the saved queue/session and
 * buffers the command until the session is live.
 *
 * Either way this service stays alive until the resulting state change
 * is published to [TilePlaybackStore] (or an 8s timeout), keeping the
 * process important enough that a cold connect+restore+replay can't be
 * frozen or killed mid-flight — then stops itself.
 */
class TileCommandService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Drop the pending stop poll so it can never keep this service (or a
        // callback into a released context) alive after destroy.
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(WearsicTileService.EXTRA_TILE_ACTION)
        if (action.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val before = TilePlaybackStore.snapshot()
        val handler = PlaybackCommandBus.tileActionHandler
        if (handler != null) {
            handler(action)
        } else {
            // Use the process-wide controller directly. Constructing a
            // PlaybackViewModel by hand left it without a ViewModelStore, so
            // its viewModelScope never cleared and this bus handler pinned it
            // (and its whole graph) for the life of the process.
            val container = (application as? WearsicApp)?.container
                ?: AppContainer.shared(application)
            val controller = container.playbackController
            PlaybackCommandBus.tileActionHandler = { controller.handleTileAction(it) }
            controller.handleTileAction(action)
        }
        awaitStoreChange(before, startId)
        return START_NOT_STICKY
    }

    private fun awaitStoreChange(before: TilePlaybackStore.Snapshot, startId: Int) {
        val deadline = SystemClock.uptimeMillis() + 8_000L
        val check = object : Runnable {
            override fun run() {
                val now = TilePlaybackStore.snapshot()
                val landed = now.trackId != before.trackId ||
                    now.isPlaying != before.isPlaying ||
                    now.hasTrack != before.hasTrack ||
                    now.title != before.title
                if (landed || SystemClock.uptimeMillis() >= deadline) {
                    stopSelf(startId)
                } else {
                    mainHandler.postDelayed(this, 250L)
                }
            }
        }
        mainHandler.postDelayed(check, 250L)
    }
}
