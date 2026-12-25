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

    fun applyChromePolicies(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)

        // Chrome URLBlocklist accepts bare domains only: no scheme, no wildcards, no path.
        // A bare domain already matches all subdomains over both HTTP and HTTPS.
        val restrictions = Bundle().apply {
            putStringArray("URLBlocklist", BLOCKED_DOMAINS.toTypedArray())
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
