package com.wearsic.app.media

/**
 * Process-wide transport command bus. The media session's media-button
 * callback (Bluetooth headphone buttons, watch crown long-presses routed
 * as media keys) forwards here so hardware buttons get EXACTLY the UI's
 * semantics — notably prev: first press restarts the song, second press
 * (within the double-tap window) goes to the previous track, while next
 * is always one press. Registered by the playback controller at init;
 * null handlers fall back to Media3's default button handling.
 */
object PlaybackCommandBus {
    @Volatile
    var previousHandler: (() -> Unit)? = null

    @Volatile
    var nextHandler: (() -> Unit)? = null

    /** Tile transport taps (toggle/next/prev) — registered by the controller
     *  so the tile's trampoline activity can execute without opening the UI. */
    @Volatile
    var tileActionHandler: ((String) -> Unit)? = null
}
