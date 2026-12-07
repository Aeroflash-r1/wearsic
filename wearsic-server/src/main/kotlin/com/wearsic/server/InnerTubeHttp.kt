package com.wearsic.server

/**
 * One JDK HTTP client for every `music.youtube.com` POST.
 *
 * [YTMusicService] (search) and [YouTubeAccountService] (artist, album,
 * mixes, account) each built an identical client, so a connection warmed by a
 * search was invisible to the artist page: DNS + TCP + TLS were paid again
 * (~250 ms measured on the watch's network). One shared client keeps the
 * keep-alive pool warm across every InnerTube call.
 *
 * The cipher order is REQUIRED, not cosmetic: music.youtube.com 400-walls
 * JVM TLS fingerprints ("Precondition check failed") while browsers pass with
 * byte-identical requests. Chrome's order is the dominant JA3 signal.
 */
internal object InnerTubeHttp {
    val client: java.net.http.HttpClient by lazy {
        val params = javax.net.ssl.SSLParameters().apply {
            cipherSuites = arrayOf(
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
            protocols = arrayOf("TLSv1.2", "TLSv1.3")
        }
        java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(8))
            .sslParameters(params)
            .build()
    }
}
