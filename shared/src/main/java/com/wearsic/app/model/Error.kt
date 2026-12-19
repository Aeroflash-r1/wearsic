package com.wearsic.app.model

/**
 * Sealed hierarchy of all application errors.
 * Enables consistent error handling, user-friendly messages, and proper error classification.
 */

sealed class WearsicError(
    override val message: String,
    open val isRetryable: Boolean = false,
    open val isFatal: Boolean = false
) : Throwable(message) {
    /**
     * User-friendly message suitable for display on the watch.
     * Short, actionable, and never exposes internal details.
     */
    open fun getDisplayMessage(): String = message
}

/**
 * The text a screen should show for this failure.
 *
 * Prefers the curated [WearsicError.getDisplayMessage] wording, so a 401 reads
 * "Unauthorized. Check API key." instead of the raw "Server error: HTTP 401"
 * that [Throwable.message] carries. Falls back to the raw message, then to
 * [fallback], so no failure can ever render as a blank error row.
 */
fun Throwable.displayMessage(fallback: String): String =
    (this as? WearsicError)?.getDisplayMessage()
        ?: message?.takeIf { it.isNotBlank() }
        ?: fallback

// ============================================================================
// Network Errors
// ============================================================================

sealed class NetworkError(
    override val message: String,
    override val isRetryable: Boolean = true
) : WearsicError(message, isRetryable) {
    /**
     * Every connectivity failure reads simply "Offline".
     *
     * The old wording leaked the configured server address into the watch UI
     * ("Cannot reach http://192.168.1.41:8080"), which looks like a crash
     * report on a round screen. The detail still lives in [message] for logs;
     * the user only needs the honest, calm state.
     */
    override fun getDisplayMessage(): String = "Offline"
}

/**
 * True when this failure means the watch could not reach the server at all.
 * Walks the cause chain (UnknownError/ExternalError keep their root in a
 * property, not Throwable.cause) and recognises the connectivity exception
 * types OkHttp/Ktor throw — including timeouts whose raw messages carry
 * the server URL, which must never reach the UI as an "error on this url".
 */
val Throwable.isOfflineFailure: Boolean
    get() {
        var current: Throwable? = this
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is NetworkError) return true
            if (current is java.net.UnknownHostException ||
                current is java.net.ConnectException ||
                current is java.net.SocketTimeoutException ||
                current is java.net.SocketException ||
                current is java.net.NoRouteToHostException ||
                current is java.io.InterruptedIOException
            ) {
                return true
            }
            val typeName = current.javaClass.name
            if (typeName.contains("ConnectTimeoutException") ||
                typeName.contains("HttpRequestTimeoutException") ||
                typeName.contains("UnresolvedAddressException")
            ) {
                return true
            }
            current = current.cause
                ?: (current as? UnknownError)?.cause
                ?: (current as? ExternalError)?.original
        }
        return false
    }

/**
 * No network connectivity detected. Unlike the transient network failures
 * above, this is not retried automatically — the caller should re-check
 * connectivity first.
 */
data object NoInternetError : NetworkError("No internet connection", isRetryable = false)

/** Connection attempt timed out */
data class TimeoutError(val timeoutMs: Long = 5000) : NetworkError("Connection timed out after ${timeoutMs}ms")

/** Host could not be resolved (DNS failure) */
data class HostUnreachableError(val host: String) : NetworkError("Cannot reach $host")

/** Server actively refused the connection */
data object ConnectionRefusedError : NetworkError("Connection refused")

/** DNS resolution failed */
data class DnsError(val hostname: String) : NetworkError("Could not resolve $hostname")

// ============================================================================
// Server Errors
// ============================================================================

sealed class ServerError(
    override val message: String,
    open val statusCode: Int,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable) {
    override fun getDisplayMessage(): String = when (statusCode) {
        400 -> "Bad request"
        401 -> "Unauthorized. Check API key."
        403 -> "Access denied"
        404 -> "Not found"
        429 -> "Server busy. Try again later."
        503 -> "Service unavailable"
        500 -> "Server error"
        502 -> "Server unavailable"
        else -> "Server error: $statusCode"
    }
}

/** Server returned a non-2xx HTTP status */
data class HttpError(
    val url: String,
    override val statusCode: Int,
    override val message: String = "HTTP $statusCode",
    /** Actionable, server-provided wording when the generic status is not enough. */
    val serverMessage: String? = null,
) : ServerError(message, statusCode) {
    /**
     * 429 (rate limited) is the one status the server explicitly asks us to
     * retry (and only after its `Retry-After` window — see the retry
     * interceptor). Every other status is a terminal answer for this request;
     * e.g. 503 surfaces so the user can decide, rather than being amplified
     * by automatic retries under contention.
     */
    override val isRetryable: Boolean get() = statusCode == 429

    override fun getDisplayMessage(): String =
        serverMessage?.takeIf { it.isNotBlank() } ?: super.getDisplayMessage()
}

/** Server is rate limiting requests */
data object RateLimitedError : ServerError("Too many requests", 429, isRetryable = true)

/** Server requires authentication */
data object UnauthorizedError : ServerError("Unauthorized", 401)

/** Requested resource not found on server */
data class NotFoundError(val resource: String) : ServerError("Not found: $resource", 404)

/** Server is temporarily unavailable (not auto-retried; surfaces for a manual retry). */
data object ServiceUnavailableError : ServerError("Service unavailable", 503)

// ============================================================================
// Validation Errors
// ============================================================================

sealed class ValidationError(
    override val message: String,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable)

/** Invalid URL scheme (not http/https) */
data class InvalidUrlError(val url: String) : ValidationError("Invalid URL: $url")

/** Empty or blank input */
data class EmptyInputError(val fieldName: String) : ValidationError("$fieldName cannot be empty")

/** Invalid track ID format */
data class InvalidTrackIdError(val trackId: String) : ValidationError("Invalid track ID: $trackId")

/** Input exceeds maximum length */
data class InputTooLongError(val fieldName: String, val maxLength: Int) : 
    ValidationError("$fieldName exceeds maximum length of $maxLength")

/** Input is shorter than the required minimum length */
data class InputTooShortError(val fieldName: String, val minLength: Int) :
    ValidationError("$fieldName must be at least $minLength characters")

/** Invalid configuration value supplied by the user (a validation failure). */
data class InvalidConfigError(val key: String, val value: String) : 
    ValidationError("Invalid value for $key: $value")

// ============================================================================
// Storage Errors
// ============================================================================

sealed class StorageError(
    override val message: String,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable)

/** Device storage is full */
data class StorageFullError(val requiredBytes: Long, val availableBytes: Long) : 
    StorageError("Storage full. Need ${requiredBytes / (1024 * 1024)}MB, have ${availableBytes / (1024 * 1024)}MB")

/** File system permission denied */
data object PermissionDeniedError : StorageError("Permission denied")

/** File not found on device */
data class FileNotFoundError(val path: String) : StorageError("File not found: $path")

/** File is corrupted or incomplete */
data class FileCorruptedError(val path: String) : StorageError("File corrupted: $path")

/** Database operation failed */
data class DatabaseError(val operation: String, val rootCause: String? = null) : 
    StorageError("Database error during $operation")

// ============================================================================
// Playback Errors
// ============================================================================

sealed class PlaybackError(
    override val message: String,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable)

/** Media file cannot be played */
data class DecodingError(val mimeType: String? = null) : 
    PlaybackError("Cannot play ${mimeType ?: "this file"}")

/** Playback was interrupted */
data object PlaybackInterruptedError : PlaybackError("Playback interrupted")

/** No valid media source */
data object NoMediaSourceError : PlaybackError("No media source")

/** Audio focus lost */
data object AudioFocusLostError : PlaybackError("Audio focus lost")

// ============================================================================
// Download Errors
// ============================================================================

sealed class DownloadError(
    override val message: String,
    override val isRetryable: Boolean = true
) : WearsicError(message, isRetryable)

/** Download was cancelled by user */
data object DownloadCancelledError : DownloadError("Download cancelled", isRetryable = false)

/** Download failed due to network */
data class DownloadNetworkError(val url: String) : DownloadError("Failed to download: $url")

/** Download file already exists with different checksum */
data class DownloadConflictError(val trackId: String) : DownloadError("Download conflict: $trackId")

/** Too many concurrent downloads */
data object TooManyDownloadsError : DownloadError("Too many downloads in progress")

// ============================================================================
// Authentication Errors
// ============================================================================

sealed class AuthError(
    override val message: String,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable)

/** Invalid API key */
data object InvalidApiKeyError : AuthError("Invalid API key")

/** API key is missing */
data object MissingApiKeyError : AuthError("API key required")

/** Session expired */
data object SessionExpiredError : AuthError("Session expired")

// ============================================================================
// Configuration Errors
// ============================================================================

sealed class ConfigError(
    override val message: String,
    override val isRetryable: Boolean = false
) : WearsicError(message, isRetryable)

/** Server URL is not configured */
data object ServerUrlNotConfiguredError : ConfigError("Server URL not configured")

// ============================================================================
// Unknown Errors
// ============================================================================

/** An unexpected error that doesn't fit other categories */
data class UnknownError(
    override val message: String,
    override val cause: Throwable? = null
) : WearsicError(message)

/**
 * Error from a third-party library. The detail is stored as [detailMessage]
 * and combined into the inherited `message` as "source: detail", so
 * `message` is never shadowed by a second property and [source]/[original]
 * stay separately available.
 */
data class ExternalError(
    val source: String,
    val detailMessage: String,
    val original: Throwable? = null
) : WearsicError("$source: $detailMessage")

// ============================================================================
// Extensions
// ============================================================================

/**
 * Convert a Throwable to a WearsicError
 */
fun Throwable.toWearsicError(): WearsicError = when {
    this is java.net.UnknownHostException -> HostUnreachableError(this.message ?: "unknown")
    this is java.net.ConnectException -> ConnectionRefusedError
    this is java.net.SocketTimeoutException -> TimeoutError()
    this is java.net.SocketException -> ConnectionRefusedError
    // Wrapped connectivity failures (OkHttp/Ktor often nest the root cause,
    // and their wrapper messages embed the server URL): classify by the
    // chain so the UI shows the calm "Offline" wording, never the raw text.
    isOfflineFailure -> ConnectionRefusedError
    this is java.io.IOException -> when (this.message) {
        "No address associated with hostname" -> DnsError(this.message ?: "unknown")
        else -> UnknownError(this.message ?: "Network error", this)
    }
    else -> UnknownError(this.message ?: "Unknown error", this)
}

/**
 * Convert an HTTP status code to a ServerError
 */
fun Int.toServerError(url: String = ""): ServerError = when (this) {
    400 -> HttpError(url, this, "Bad request")
    401 -> UnauthorizedError
    403 -> HttpError(url, this, "Forbidden")
    404 -> NotFoundError(url)
    429 -> RateLimitedError
    500 -> HttpError(url, this, "Internal server error")
    502 -> HttpError(url, this, "Bad gateway")
    503 -> ServiceUnavailableError
    else -> HttpError(url, this, "HTTP $this")
}
