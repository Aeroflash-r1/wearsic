package com.wearsic.server

import okhttp3.OkHttpClient

/**
 * One shared OkHttp client for every `music.youtube.com` POST.
 *
 * [YTMusicService] (search) and [YouTubeAccountService] (artist, album,
 * mixes, account) share this client so a connection warmed by a search is
 * reused by the artist page instead of paying DNS + TCP + TLS again.
 *
 * The cipher order is REQUIRED, not cosmetic: music.youtube.com 400-walls
 * JVM TLS fingerprints ("Precondition check failed") while browsers pass with
 * byte-identical requests. Chrome's order is the dominant JA3 signal.
 *
 * OkHttp (not java.net.http) is used because Android's android.jar has no
 * java.net.http package; see [ServerHttp].
 */
internal object InnerTubeHttp {
    val client: OkHttpClient by lazy { ServerHttp.newInnerTubeClient() }
}
