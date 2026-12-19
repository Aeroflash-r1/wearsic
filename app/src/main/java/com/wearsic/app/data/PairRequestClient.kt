package com.wearsic.app.data

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.Wearable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Asks the paired phone to send its server address + key over the Wear OS
 * Data Layer (`/wearsic/v1/pair-request`). The phone's PhoneMessageService
 * answers this node with the same pair of messages the phone's "Pair my
 * watch" button pushes, so pairing can start from the wrist with one tap.
 */
object PairRequestClient {

    const val PATH = "/wearsic/v1/pair-request"

    data class Result(val sentTo: Int, val names: List<String>, val error: String? = null)

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }

    /** Returns how many connected phone nodes received the request. */
    suspend fun request(context: Context): Result = try {
        val nodes = Wearable.getNodeClient(context).connectedNodes.awaitResult()
        var sent = 0
        val names = mutableListOf<String>()
        for (node in nodes) {
            runCatching {
                Wearable.getMessageClient(context)
                    .sendMessage(node.id, PATH, ByteArray(0))
                    .awaitResult()
                sent++
                names += node.displayName
            }
        }
        if (sent == 0) {
            Result(
                sentTo = 0,
                names = names,
                error = "No phone answered — open the Wear OS app on the phone and retry",
            )
        } else {
            Result(sent, names)
        }
    } catch (e: Exception) {
        Result(0, emptyList(), e.message ?: "Wear OS Data Layer unavailable on this watch")
    }
}
