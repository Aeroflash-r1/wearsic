package com.wearsic.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast

internal const val APP_UPDATE_PREFS = "app_update"
internal const val KEY_INSTALL_ERROR = "install_error"
internal const val ACTION_INSTALL_RESULT = "com.wearsic.app.action.INSTALL_RESULT"

/**
 * Receives the package-installer session result.
 *
 * The installer always answers on the PendingIntent handed to
 * [PackageInstaller.Session.commit]: success (the app is being replaced),
 * a request for user confirmation, or a failure such as a signature mismatch.
 * The confirmation intent MUST be launched here — Android does not open it
 * automatically for a broadcast receiver.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                // The package was replaced; this process is going away. No UI
                // is needed and the new version starts from a clean launch.
            }

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The system hands back the confirmation activity to start.
                val confirm = extractIntent(intent)
                if (confirm == null) {
                    report(context, "Could not open the install confirmation")
                    return
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirm) }
                    .onFailure { report(context, "Could not open the install confirmation") }
            }

            else -> {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                report(context, friendlyMessage(raw, status))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    /**
     * Turns the installer's raw status into something actionable on a watch.
     * The exact strings differ across Wear OS versions, so match loosely.
     */
    private fun friendlyMessage(raw: String?, status: Int): String = when {
        raw == null -> "Install failed (status $status)"
        raw.contains("UPDATE_INCOMPATIBLE", ignoreCase = true) ||
            raw.contains("signatures do not match", ignoreCase = true) ->
            "Signature mismatch — this APK is signed with a different key. Remove the test build once, then install the release."
        raw.contains("VERSION_DOWNGRADE", ignoreCase = true) ->
            "The watch already runs a newer build than the server offers."
        raw.contains("INSUFFICIENT_STORAGE", ignoreCase = true) ->
            "Not enough storage on the watch for the update."
        raw.contains("USER_RESTRICTED", ignoreCase = true) ||
            raw.contains("UNKNOWN_APP", ignoreCase = true) ->
            "Install permission is off — allow installs for Wearsic and try again."
        else -> "Install failed: ${raw.take(120)}"
    }

    /**
     * Persist for the Settings row (the user may miss a brief toast) and show
     * a toast now. The persisted message is consumed by the next update check.
     */
    private fun report(context: Context, message: String) {
        runCatching {
            context.getSharedPreferences(APP_UPDATE_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_INSTALL_ERROR, message).apply()
        }
        runCatching {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
}
