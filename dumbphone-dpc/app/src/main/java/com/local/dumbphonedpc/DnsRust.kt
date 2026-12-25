package com.local.dumbphonedpc

/**
 * JNI bridge to the Rust DNS core (`libdegoop_dns.so`, see
 * `dumbphone-dpc/rust/degoop-dns/`). Build it with `scripts/build-rust.sh`.
 *
 * The library is loaded lazily and defensively: a device without a matching
 * ABI (e.g. a 32-bit-only phone) must degrade to "VPN unavailable", never
 * crash the process with an UnsatisfiedLinkError.
 */
object DnsRust {
    @Volatile private var libAvailable: Boolean? = null

    fun available(): Boolean {
        libAvailable?.let { return it }
        synchronized(this) {
            libAvailable?.let { return it }
            val ok = try {
                System.loadLibrary("degoop_dns")
                true
            } catch (_: Throwable) {
                false
            }
            libAvailable = ok
            return ok
        }
    }

    /** Load (or reload) the hosts file. Returns false if missing/empty. */
    external fun nativeLoadBlocklist(path: String): Boolean

    external fun nativeBlocklistCount(): Long

    external fun nativeIsBlocked(domain: String): Boolean

    /** Ask the blocking tun loop to exit (reconnect or service stop). */
    external fun nativeStop()

    /** Temporarily permit TCP/853 while validating a strict Private DNS host. */
    external fun nativeSetAllowDot(allow: Boolean)

    /** Diagnostic ring buffer from the tun loop. */
    external fun nativeGetTrace(): String

    /** Diagnostic: UDP/53 query from native code, returns result string. */
    external fun nativeUdpProbe(server: String): String


    /**
     * Blocking tun loop: parse packets, answer blocked queries with
     * NXDOMAIN, forward the rest to the upstream mapped by alias IP.
     * Returns on stop or fd error; the caller re-establishes with backoff.
     * Lists are comma-joined strings (see nativeRunVpn for why).
     */
    external fun nativeRunVpn(
        fd: Int,
        aliasesCsv: String,
        upstreamsCsv: String,
        heartbeatPath: String,
        service: Any
    )
}
