package com.wearsic.app.tile

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.wearsic.app.media.PlaybackCommandBus
import com.wearsic.app.ui.viewmodel.PlaybackViewModel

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
            val viewModel = PlaybackViewModel(application as Application)
            PlaybackCommandBus.tileActionHandler = { viewModel.handleTileAction(it) }
            viewModel.handleTileAction(action)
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
