package com.wearsic.app.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * True while the current composition's lifecycle is at least [minState].
 *
 * WHY THIS EXISTS
 * ---------------
 * A `LaunchedEffect` survives the activity being stopped: the composition is
 * kept alive by the Compose view for as long as the window exists, so any
 * animation loop, poller or ticker started from one keeps running after
 * `onStop()` — including on a watch whose screen is off, or while it shows the
 * ambient (always-on) layer where the activity is only PAUSED (state STARTED,
 * not RESUMED).
 *
 * That is exactly the state a watch spends most of its life in: music playing,
 * screen dark. Every `while (isActive) { delay(…) }` in a visible screen was
 * therefore waking the CPU (and rotating a full-screen artwork layer) for work
 * nobody could see.
 *
 * `collectAsStateWithLifecycle` already handles the flow collections; this
 * covers the imperative loops that sit inside `LaunchedEffect`, where nothing
 * else does. The default is [Lifecycle.State.RESUMED] so the ambient layer —
 * which deliberately renders nothing from the app — costs nothing either.
 *
 * Usage:
 *
 *     val active by rememberCompositionActive()
 *     LaunchedEffect(active, …) {
 *         if (!active) return@LaunchedEffect   // stopped: render the settled value
 *         while (isActive) { … }
 *     }
 *
 * Returning to the active state re-keys the effect, so the loop restarts and
 * re-anchors itself from fresh state instead of drifting.
 */
@Composable
fun rememberCompositionActive(
    minState: Lifecycle.State = Lifecycle.State.RESUMED,
): State<Boolean> {
    // Preview / screenshot renders have no lifecycle owner at all: report
    // active so previews and Roborazzi captures look like the real thing.
    if (LocalInspectionMode.current) return remember { mutableStateOf(true) }

    val lifecycleOwner = LocalLifecycleOwner.current
    val active = remember(lifecycleOwner, minState) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(minState))
    }

    DisposableEffect(lifecycleOwner, minState) {
        val observer = LifecycleEventObserver { _, _ ->
            active.value = lifecycleOwner.lifecycle.currentState.isAtLeast(minState)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return active
}

/** Convenience: [rememberCompositionActive]'s value without reading a [State]. */
@Composable
fun isCompositionActive(minState: Lifecycle.State = Lifecycle.State.RESUMED): Boolean =
    rememberCompositionActive(minState).value

/** Exposed for tests / previews that need the owner rather than the flag. */
@Composable
fun rememberLifecycleOwner(): LifecycleOwner = LocalLifecycleOwner.current