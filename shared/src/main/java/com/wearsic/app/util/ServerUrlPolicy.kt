package com.wearsic.app.util

/**
 * Decides whether a server address may use plain `http://`.
 *
 * Wearsic supports two deployment modes: a self-hosted server on the local
 * network (plain HTTP is normal there) and a remote server behind HTTPS
 * (Cloudflare Worker/Tunnel, reverse proxy). The API key, audio and update
 * downloads all cross this connection, so cleartext is only acceptable when
 * the traffic never leaves the local network.
 *
 * Android's `network_security_config.xml` can express domains but NOT CIDR
 * ranges, so it cannot describe "all of 192.168.0.0/16". This policy is the
 * real guard, applied both when validating a server URL and by the OkHttp
 * interceptor in [com.wearsic.app.network.WearsicHttp].
 *
 * Allowed over http:
 *  - `localhost`, `*.localhost`, `*.local` (mDNS),
 *  - single-label hostnames (`wearsic`, `myserver`) — local DNS names,
 *  - loopback, RFC1918, link-local, CGNAT/Tailscale (100.64.0.0/10) and
 *    IPv6 ULA/link-local literals.
 * Everything else (public domains and public IPs) must use https.
 */
object ServerUrlPolicy {

    /**
     * User opt-in (Settings): allow plain http:// to public hosts, e.g. a
     * self-hosted server behind the user's own port forwarding. OFF by
     * default — when on, the API key travels unencrypted. Driven from
     * the preferences flow in WearsicApp.
     */
    @Volatile
    var allowPublicHttp: Boolean = false

    /** True when [host] denotes a local/private network target. */
    fun isLocalNetworkHost(host: String): Boolean {
        val h = host.trim().lowercase().removeSurrounding("[", "]").removeSuffix(".")
        if (h.isEmpty()) return false
        if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
        if (h.endsWith(".localhost") || h.endsWith(".local")) return true

        // IPv6 literal (contains ':'). Loopback is handled above; allow
        // link-local fe80::/10 and unique-local fc00::/7 only.
        if (h.contains(':')) {
            val firstHextet = h.substringBefore(':').ifEmpty { "0" }
            val value = firstHextet.toIntOrNull(16) ?: return false
            if (value and 0xffc0 == 0xfe80) return true // fe80::/10 link-local
            if (value and 0xfe00 == 0xfc00) return true // fc00::/7 unique-local
            // IPv4-mapped form: ::ffff:192.168.1.5
            if (h.startsWith("::ffff:")) {
                val tail = h.substringAfter("::ffff:")
                if (tail.contains('.')) return isPrivateIpv4(tail)
            }
            return false
        }

        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
            // Leading-zero octets are ambiguous: java.net.URI reads "010" as
            // ten, OkHttp reads it as octal (8). Refuse the ambiguous form
            // rather than disagree with the actual HTTP stack.
            if (parts.any { it.length > 1 && it.startsWith("0") }) return false
            return isPrivateIpv4(h)
        }
        // Single-label hostname: a LAN name, not a public FQDN. All-digit or
        // hex-numeric labels are IPv4 shorthands ("http://134744072" is
        // 8.8.8.8), never LAN names.
        if (parts.size == 1) {
            if (h.all(Char::isDigit)) return false
            if (h.matches(Regex("0x[0-9a-f]+"))) return false
            return true
        }
        return false
    }

    private fun isPrivateIpv4(host: String): Boolean {
        val octets = host.split('.').map { it.toIntOrNull() ?: return false }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return false
        val (a, b) = octets
        return when {
            a == 127 -> true // loopback
            a == 10 -> true // 10.0.0.0/8
            a == 192 && b == 168 -> true // 192.168.0.0/16
            a == 172 && b in 16..31 -> true // 172.16.0.0/12
            a == 100 && b in 64..127 -> true // 100.64.0.0/10 shared (CGNAT/Tailscale)
            a == 169 && b == 254 -> true // 169.254.0.0/16 link-local
            a == 0 -> true // "this network" (0.0.0.0)
            else -> false
        }
    }

    /** True when [scheme] + [host] may be used (http only for local hosts,
     *  unless the user opted in to public HTTP in Settings). */
    fun isCleartextAllowed(scheme: String, host: String): Boolean =
        !scheme.equals("http", ignoreCase = true) || allowPublicHttp || isLocalNetworkHost(host)
}
