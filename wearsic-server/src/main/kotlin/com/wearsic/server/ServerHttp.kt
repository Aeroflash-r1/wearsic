package com.wearsic.server

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion

/** Minimal response surface shared by the server's internal HTTP calls. */
internal class ServerHttpResponse(
    val code: Int,
    val body: String,
    val headers: Headers,
    val finalUrl: String = "",
) {
    fun header(name: String): String? = headers[name]
}

/**
 * OkHttp transport shared by the server engine.
 *
 * Why OkHttp instead of java.net.http: Android's android.jar does not contain
 * `java.net.http.*`, so the embedded phone host on ART failed with
 * NoClassDefFoundError as soon as an InnerTube / lyrics / AI path touched a
 * JDK HttpClient. OkHttp is already on the phone classpath and works on both
 * the JVM (Termux/Docker/Linux) and Android.
 */
internal object ServerHttp {
    private val INNER_TUBE_CIPHERS = arrayOf(
        "TLS_AES_128_GCM_SHA256",
        "TLS_AES_256_GCM_SHA384",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
    )

    /**
     * Chrome's cipher order is REQUIRED for music.youtube.com's TLS
     * fingerprint check (see InnerTubeHttp's original comment): the endpoint
     * 400-walls JVM TLS fingerprints while browsers pass byte-identical
     * requests.
     */
    private val INNER_TUBE_TLS = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .cipherSuites(*INNER_TUBE_CIPHERS)
        .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        .build()

    fun newInnerTubeClient(connectTimeoutMs: Long = 8_000L): OkHttpClient =
        OkHttpClient.Builder()
            .connectionSpecs(listOf(INNER_TUBE_TLS))
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    fun newNewPipeClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
}

/** Runs an OkHttp call off the caller's coroutine and resumes with the body text. */
internal suspend fun OkHttpClient.awaitText(
    request: Request,
    timeoutMs: Long? = null,
): ServerHttpResponse {
    val call = newCall(request)
    if (timeoutMs != null) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        val body = r.body?.string().orEmpty()
                        if (cont.isActive) {
                            cont.resume(
                                ServerHttpResponse(
                                    code = r.code,
                                    body = body,
                                    headers = r.headers,
                                    finalUrl = r.request.url.toString(),
                                )
                            )
                        }
                    }
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                } catch (e: Throwable) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        })
    }
}

/** Blocking variant for NewPipeExtractor's synchronous Downloader contract. */
internal fun OkHttpClient.executeText(
    request: Request,
    timeoutMs: Long? = null,
): ServerHttpResponse {
    val call = newCall(request)
    if (timeoutMs != null) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
    return call.execute().use { r ->
        ServerHttpResponse(
            code = r.code,
            body = r.body?.string().orEmpty(),
            headers = r.headers,
            finalUrl = r.request.url.toString(),
        )
    }
}
