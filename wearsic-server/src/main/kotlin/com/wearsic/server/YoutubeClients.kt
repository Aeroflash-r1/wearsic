package com.wearsic.server

/**
 * YouTube InnerTube client identities — THE file to edit when extraction
 * breaks because YouTube rejects/rotates a client.
 *
 * Everything a future fix needs is here: client names/versions, user
 * agents, and the profile lists ranked by stream-URL survival
 * ([LEAN_CLIENTS], VISIONOS first because iOS URLs die at the CDN's 1 MB
 * wall) and by metadata shape ([NEXT_CLIENTS], WEB only because it alone
 * still answers the related rail in a parseable lockup form).
 *
 * Live facts that shaped this (verified by probing, see git history):
 *  - VISIONOS stream URLs survive where IOS URLs 403 at exactly 1 MB.
 *  - VISIONOS requires a session visitorData or answers LOGIN_REQUIRED.
 *  - IOS/ANDROID_VR `next` payloads became 7 MB blobs with no usable rows;
 *    WEB answers a tidy ~450 KB lockup list.
 *  - EX-ANDROID (HTTP 400 / ciphered URLs) and TVHTML5 were dropped.
 *
 * Extracted verbatim from YoutubeGateway's companion object.
 */

internal const val IOS_CLIENT_VERSION = "21.03.2"
internal const val IOS_USER_AGENT =
    "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_7_2 like Mac OS X; en_US)"

/**
 * InnerTube client identities for the lean fast path.
 *
 * VISIONOS FIRST: live-verified, its resolved URLs stream whole songs
 * where `c=IOS` URLs die at EXACTLY 1 MB (403) on throttled networks
 * — same CDN host, same itag, same IP: a VISIONOS URL pulled 2 MB+
 * clean in under a second while the IOS one refused byte 1048576.
 * That 1 MB wall IS the "stalls at 1:04" bug (1 MB ≈ 64 s at
 * 128 kbps). VISIONOS also needs the session visitor id (see
 * [currentVisitorData]) or it answers LOGIN_REQUIRED.
 *
 * The remaining clients are rotation sources: each mints URLs from
 * its own family, and the proxy rotates across pooled tickets
 * byte-exact when one refuses mid-song.
 */
internal data class LeanClientProfile(
    val clientName: String,
    val clientVersion: String,
    val clientIdHeader: String,
    val userAgent: String,
    val contextFields: String,
    /**
     * Client needs the session visitor id in its payload. Only
     * VISIONOS does (IOS works cookie-less without one), and keeping
     * it to that single branch lets the visitor-id fetch overlap the
     * other clients' POSTs instead of serializing in front of them.
     */
    val wantsVisitorData: Boolean = false,
)

internal val LEAN_CLIENTS: List<LeanClientProfile> = listOf(
    LeanClientProfile(
        clientName = "VISIONOS", clientVersion = "1.02", clientIdHeader = "",
        userAgent = VISIONOS_USER_AGENT,
        contextFields = """"deviceModel":"RealityDevice14,1","deviceMake":"Apple","osName":"visionOS","osVersion":"25.6.0.0",""",
        wantsVisitorData = true,
    ),
    LeanClientProfile(
        clientName = "IOS", clientVersion = IOS_CLIENT_VERSION, clientIdHeader = "5",
        userAgent = IOS_USER_AGENT,
        contextFields = """"deviceModel":"iPhone16,2","deviceMake":"Apple","osName":"iOS","osVersion":"18.7.2",""",
    ),
    LeanClientProfile(
        clientName = "ANDROID_VR", clientVersion = "1.60.19", clientIdHeader = "28",
        userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; GB) gzip",
        contextFields = """"deviceModel":"Quest 3","deviceMake":"Oculus","osName":"Android","osVersion":"12","androidSdkVersion":32,""",
    ),
)

// Ex-ANDROID (HTTP 400 / ciphered URLs only) and TVHTML5 (YouTube: "no
// longer supported in this application or device") were dropped after
// live probing — they only added latency to every resolve.

internal const val WEB_CLIENT_VERSION = "2.20250101.00.00"
internal const val WEB_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0"

/**
 * InnerTube identities for the lean `next` (related rail) read — a
 * DIFFERENT question from [LEAN_CLIENTS], which is ranked by stream
 * URL survival. Measured live: WEB answers the related rail as a
 * tidy `lockupViewModel` list in ~450KB, while IOS/ANDROID/visionOS
 * now answer in the new "element" format — a 7MB blob whose rows
 * carry no `lockupViewModel`, `compactVideoRenderer` or `videoId` at
 * any depth (verified by scanning the whole payload). Asking those
 * clients for `next` therefore cost 15x the bytes and yielded
 * nothing, which is what made "Made for you" fall back to a full
 * ~10s extraction for every one of its six seeds.
 */
internal val NEXT_CLIENTS: List<LeanClientProfile> = listOf(
    LeanClientProfile(
        clientName = "WEB", clientVersion = WEB_CLIENT_VERSION, clientIdHeader = "1",
        userAgent = WEB_USER_AGENT,
        contextFields = "",
    ),
)

internal const val VISIONOS_USER_AGENT =
    "com.google.visionos.youtube/1.02 (RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; en_US)"
