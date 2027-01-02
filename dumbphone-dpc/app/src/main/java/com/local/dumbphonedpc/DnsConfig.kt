package com.local.dumbphonedpc

/**
 * Fixed configuration for the local DNS VPN (DNSNet-style).
 *
 * There is deliberately no UI and no stored config: the upstream list, the
 * hosts-file URL (see [HostsSyncWorker]) and the Signal/WhatsApp whitelist
 * (in the Rust core) are compiled in. The only way to change them is a new
 * app version.
 */
object DnsConfig {
    /** Upstream resolvers, in priority order. Each gets one alias IP. */
    val UPSTREAMS = listOf(
        "1.1.1.1",          // Cloudflare
        "1.0.0.1",          // Cloudflare
        "9.9.9.9",          // Quad9
        "149.112.112.112",  // Quad9
    )

    /** Virtual address of the tunnel itself (documentation prefix). */
    const val VIRTUAL_ADDRESS = "192.0.2.1"

    /** Alias IP for upstream [index] — routed /32 into the VPN only. */
    fun aliasFor(index: Int): String = "192.0.2.${index + 2}"

    /** Android Auto must never see the VPN, or it refuses to connect.
     *  GMS/GSF share the com.google.uid.shared UID and carry AA transport/setup.
     *  WhatsApp/Signal bypass the VPN entirely so calls/messages are never affected. */
    val VPN_EXCLUDED_PACKAGES = listOf(
        "com.google.android.projection.gearhead",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.whatsapp",
        "org.thoughtcrime.securesms",
    )

    /** Steven Black variant used by [HostsSyncWorker] (with ads/malware base). */
    const val HOSTS_URL =
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/fakenews-gambling-porn-social/hosts"
}
