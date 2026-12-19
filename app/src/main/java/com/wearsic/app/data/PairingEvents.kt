package com.wearsic.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process outcome of the last Data Layer pairing/handoff the watch
 * applied, so the Settings screen can show "Paired with …" even though the
 * listener service runs as a separate component. The system toast alone was
 * easy to miss on a watch, which made a successful push look like nothing
 * happened.
 */
object PairingEvents {
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    fun post(message: String) {
        _status.value = message
    }
}
