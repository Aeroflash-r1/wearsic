package com.wearsic.app.tile

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.wearsic.app.MainActivity

/**
 * Invisible trampoline behind the tile's transport buttons.
 *
 * The tile can only launch activities, and [TileCommandService] does the
 * actual work — so this activity's only job is to forward the command
 * and finish. It MUST finish inside [onCreate]: the NoDisplay theme
 * crashes the process if the activity is still alive at onResume.
 *
 * The "queue" action is the exception: it belongs to the app UI, so it
 * goes straight to [MainActivity], whose navigation host opens the
 * Queue screen.
 */
class TileCommandActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent?.getStringExtra(WearsicTileService.EXTRA_TILE_ACTION)
        if (!action.isNullOrBlank()) {
            if (action == "queue") {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        putExtra(WearsicTileService.EXTRA_TILE_ACTION, action)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                )
            } else {
                startService(
                    Intent(this, TileCommandService::class.java).apply {
                        putExtra(WearsicTileService.EXTRA_TILE_ACTION, action)
                    }
                )
            }
        }
        finish()
    }
}
