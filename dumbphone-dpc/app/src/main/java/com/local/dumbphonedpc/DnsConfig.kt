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

    /** Package id of the Morphe-patched Messenger build that this device
     *  manages. The APK is signed/patched offline and re-packaged with this
     *  exact package id — do not point the server at an APK carrying any
     *  other id, or neither the allowlist nor the VPN exclusion below will
     *  match. Renaming the official Messenger package (com.facebook.orca)
     *  is deliberate: a patched build must never collide with or silently
     *  fail to install over the Play Store app (signature mismatch). */
    const val MANAGED_MESSENGER_PACKAGE = "com.local.dumbphonedpc.messenger"

    /** Android Auto must never see the VPN, or it refuses to connect.
     *  GMS/GSF share the com.google.uid.shared UID and carry AA transport/setup.
     *  The managed Morphe-patched Messenger is excluded the same way: its
     *  upstream endpoints (Meta's backend) would be dead without network
     *  access, which is what the allowlist in AppBlocklist is for. The patch
     *  itself (no feed button) happens offline; there is no network-side
     *  equivalent to filter it out. */
    val VPN_EXCLUDED_PACKAGES = listOf(
        "com.google.android.projection.gearhead",
        "com.google.android.gms",
        "com.google.android.gsf",
        MANAGED_MESSENGER_PACKAGE,
    )

    /** Steven Black variant used by [HostsSyncWorker] (with ads/malware base). */
    const val HOSTS_URL =
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/fakenews-gambling-porn-social/hosts"
}
