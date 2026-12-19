package com.wearsic.app.data

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.Wearable
import com.wearsic.app.model.HandoffPayload
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Sends a playback handoff to the phone over the Wear OS Data Layer.
 * The phone's WearsicMessageService applies it to its own player, so the
 * queue moves between devices instead of silently stopping.
 */
object HandoffClient {

    const val PATH = "/wearsic/v1/handoff"

    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }

    /** Returns how many connected nodes received the handoff. */
    suspend fun send(context: Context, payload: HandoffPayload): Int {
        val nodes = Wearable.getNodeClient(context).connectedNodes.awaitResult()
        if (nodes.isEmpty()) return 0
        val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        var sent = 0
        for (node in nodes) {
            runCatching {
                Wearable.getMessageClient(context).sendMessage(node.id, PATH, bytes).awaitResult()
                sent++
            }
        }
        return sent
    }
}
