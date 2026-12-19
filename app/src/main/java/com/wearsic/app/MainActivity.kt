package com.wearsic.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.content.Intent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.wearsic.app.ui.navigation.WearsicApp
import com.wearsic.app.ui.theme.WearsicBlack
import com.wearsic.app.ui.theme.WearsicTheme

class MainActivity : ComponentActivity() {

    companion object {
        /** Intent extra attached by the media notification's session activity. */
        const val EXTRA_OPEN_PLAYER = "com.wearsic.app.extra.OPEN_PLAYER"

        /** Observable so a tile tap landing while the app is already in the
         *  foreground (onNewIntent) is consumed immediately, not only on
         *  the next cold start. */
        val pendingTileAction = mutableStateOf<String?>(null)

        /**
         * Set when the app is opened from the media notification. The nav
         * host observes this snapshot state and routes straight to the player
         * instead of the library home screen; it resets itself once consumed.
         */
        val openPlayerRequest = mutableStateOf(false)

        /**
         * Pairing payload from a `wearsic://setup?url=…&key=…` deep link
         * (url, key). Observable like [openPlayerRequest]: the nav host
         * saves both into Settings and lands there so the fill is visible.
         */
        val pendingSetup = mutableStateOf<Pair<String, String>?>(null)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Media notification permission result; playback works regardless. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StartupDiagnostics.log(this, "activity-oncreate")

        // Media notifications require POST_NOTIFICATIONS on API 33+ (Wear OS 6).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        handleOpenIntent(intent)

        setContent {
            WearsicTheme {
                // COLD-START CRITICAL SECTION
                //
                // The system splash screen (and its ANR window) lasts until
                // the FIRST frame is drawn. Building the ViewModel, the
                // repositories, the DataStore and the whole navigation graph
                // during that first composition is what produced the
                // "stuck on the opening screen, then the app closes" reports.
                //
                // So the first frame is deliberately trivial — a plain
                // backdrop — and the real app is composed on the NEXT frame,
                // after the splash has already been dismissed. Cold start is
                // no longer gated on it.
                var contentReady by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { contentReady = true }

                // Scale all app text up for comfortable reading on the watch
                // (1.25x lifts the smallest 8-12sp labels to a readable size).
                val density = LocalDensity.current

                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = 1.25f)
                ) {
                    if (contentReady) {
                        WearsicApp()
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(WearsicBlack)
                        )
                    }
                }
            }
        }
    }

    /**
     * Idle-process lifecycle (Galaxy Watch splash-freeze fix): when the UI
     * goes away with nothing playing, the process-wide playback controller
     * releases itself after a grace delay and the media service stops, so
     * the next launch starts a fresh process instead of attaching to a
     * freezer-frozen cached one (splash stuck, then auto-close). Playing
     * playback keeps everything alive. See WearsicPlaybackController.
     */
    private fun playbackControllerOrNull() =
        (application as? com.wearsic.app.WearsicApp)?.container?.playbackController

    override fun onStart() {
        super.onStart()
        playbackControllerOrNull()?.onUiVisible()
    }

    override fun onStop() {
        playbackControllerOrNull()?.onUiHidden()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            val controller = playbackControllerOrNull()
            if (controller != null && !controller.hasActivePlayback()) {
                controller.release()
            }
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpenIntent(intent)
    }

    private fun handleOpenIntent(intent: Intent?) {
        val action = intent?.getStringExtra("tile_action")
        if (!action.isNullOrBlank()) {
            pendingTileAction.value = action
        }
        // Tapping the media notification must land on the player, not home.
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true) {
            openPlayerRequest.value = true
        }
        // Pairing deep link (wearsic pair / setup page "Pair your watch").
        parseSetupDeepLink(intent?.dataString)?.let { pendingSetup.value = it }
    }
}

/**
 * Parses `wearsic://setup?url=<enc>&key=<enc>` into (url, key). Pure
 * string work (no android Uri) so it unit-tests on the JVM. The URL is
 * required and must be http(s). The key is OPTIONAL: a keyless LAN server is
 * a supported setup, so `key=` (or no key parameter at all) means "clear the
 * stored key" — matching the pairing-message and manual-entry rules.
 */
internal fun parseSetupDeepLink(data: String?): Pair<String, String>? {
    if (data.isNullOrBlank() || !data.startsWith("wearsic://setup")) return null
    val query = data.substringAfter('?', "")
    if (query.isEmpty()) return null
    val params = query.split('&').mapNotNull { part ->
        val eq = part.indexOf('=')
        if (eq <= 0) null else {
            val k = runCatching { java.net.URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrNull()
            val v = runCatching { java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull()
            if (k != null && v != null) k to v else null
        }
    }.toMap()
    val url = params["url"]?.trim()?.trimEnd('/')?.takeIf {
        it.startsWith("http://") || it.startsWith("https://")
    } ?: return null
    val key = params["key"]?.trim() ?: ""
    return url to key
}
