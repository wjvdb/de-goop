package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Bundle

/**
 * Pushes a URL blocklist into Chrome via managed app restrictions (URLBlocklist).
 *
 * This is the only MDM-enforceable way to block websites inside Chrome on Android:
 * public DNS filters don't include main social sites like youtube.com/douyin.com, and
 * Chrome itself doesn't expose a user blocklist. Device owner can set app restrictions
 * directly, and Chrome enforces them (administrator-blocked page).
 */
object ChromePolicyManager {
    private const val CHROME_PACKAGE = "com.android.chrome"
    private const val PREFS = "chrome_policy"
    private const val KEY_USER_BLOCKED_DOMAINS = "user_blocked_domains"

    /** Social media / content platforms to block in Chrome. */
    private val BLOCKED_DOMAINS = listOf(
        "youtube.com", "youtu.be", "netflix.com", "douyin.com", "tiktok.com",
        "instagram.com", "facebook.com", "reddit.com", "snapchat.com",
        "pinterest.com", "tumblr.com", "linkedin.com", "twitch.tv",
        "x.com", "twitter.com", "weibo.com", "zhihu.com", "xiaohongshu.com",
        "bilibili.com", "douban.com", "quora.com", "medium.com", "9gag.com",
        "dailymotion.com", "deviantart.com", "flickr.com", "buzzfeed.com",
        "imgur.com", "vimeo.com", "threads.net", "bsky.app"
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getUserBlockedDomains(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_USER_BLOCKED_DOMAINS, emptySet())?.toSet() ?: emptySet()

    fun normalizeDomain(raw: String): String? {
        var s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.removePrefix("www.")
        s = s.trim('.')
        if (!s.contains('.') || s.contains(' ') ) return null
        if (!Regex("^[a-z0-9.-]+$").matches(s)) return null
        return s
    }

    fun addUserBlockedDomain(context: Context, raw: String): String? {
        val domain = normalizeDomain(raw) ?: return null
        val cur = getUserBlockedDomains(context).toMutableSet()
        cur.add(domain)
        prefs(context).edit().putStringSet(KEY_USER_BLOCKED_DOMAINS, cur).apply()
        applyChromePolicies(context)
        return domain
    }

    fun applyChromePolicies(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)

        val allDomains = (BLOCKED_DOMAINS + getUserBlockedDomains(context)).distinct()
        // Chrome URLBlocklist accepts bare domains only: no scheme, no wildcards, no path.
        // A bare domain already matches all subdomains over both HTTP and HTTPS.
        val restrictions = Bundle().apply {
            putStringArray("URLBlocklist", allDomains.toTypedArray())
            // Chrome managed policies: no NTP feed suggestions, block notifications,
            // enforce Google SafeSearch and YouTube restricted mode.
            putBoolean("NTPContentSuggestionsEnabled", false)
            putString("DefaultNotificationsSetting", "2")
            putBoolean("ForceGoogleSafeSearch", true)
            putString("ForceYouTubeRestrict", "2")
            // Disable Chrome's built-in DoH and async DNS client so queries go
            // through the Android resolver into the local DNS VPN filter.
            putString("DnsOverHttpsMode", "off")
            putBoolean("BuiltInDnsClientEnabled", false)
        }
        try {
            dpm.setApplicationRestrictions(admin, CHROME_PACKAGE, restrictions)
        } catch (_: Exception) {}
    }
}
