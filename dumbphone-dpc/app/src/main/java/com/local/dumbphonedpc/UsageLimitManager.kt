package com.local.dumbphonedpc

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process

object UsageLimitManager {
    private const val PREFS = "usage_limits"
    private const val KEY_WATCHED = "watched_packages"
    private const val KEY_PROMPTED = "prompted_packages"
    private const val LIMIT_MS = 30L * 60L * 1000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun watchedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_WATCHED, emptySet())?.toSet() ?: emptySet()

    fun setWatched(context: Context, pkg: String, watched: Boolean) {
        val current = watchedPackages(context).toMutableSet()
        if (watched) current.add(pkg) else current.remove(pkg)
        prefs(context).edit().putStringSet(KEY_WATCHED, current).apply()
    }

    fun wasPrompted(context: Context, pkg: String): Boolean =
        prefs(context).getStringSet(KEY_PROMPTED, emptySet())?.contains(pkg) == true

    fun markPrompted(context: Context, pkg: String) {
        val current = prefs(context).getStringSet(KEY_PROMPTED, emptySet())?.toMutableSet() ?: mutableSetOf()
        current.add(pkg)
        prefs(context).edit().putStringSet(KEY_PROMPTED, current).apply()
    }

    fun clearPrompted(context: Context, pkg: String) {
        val current = prefs(context).getStringSet(KEY_PROMPTED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (current.remove(pkg)) prefs(context).edit().putStringSet(KEY_PROMPTED, current).apply()
    }

    fun usageMs(context: Context, pkg: String): Long {
        if (!hasUsageAccess(context)) return 0L
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return 0L
        val end = System.currentTimeMillis()
        val start = end - 24L * 60L * 60L * 1000L
        return try {
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end) ?: return 0L
            stats.filter { it.packageName == pkg }.maxOfOrNull { it.totalTimeInForeground } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun isOverLimit(context: Context, pkg: String): Boolean =
        hasUsageAccess(context) && usageMs(context, pkg) >= LIMIT_MS

    fun overLimitPackages(context: Context, candidates: Collection<String>? = null): List<String> {
        if (!hasUsageAccess(context)) return emptyList()
        val pkgs = candidates ?: watchedPackages(context)
        if (pkgs.isEmpty()) return emptyList()
        return pkgs.filter { pkg ->
            !wasPrompted(context, pkg) &&
                !AppBlocklist.getUserBlockedPackages(context).contains(pkg) &&
                !AppBlocklist.isBlocked(context, pkg) &&
                usageMs(context, pkg) >= LIMIT_MS
        }
    }

    fun allOverLimitApps(context: Context): List<String> {
        if (!hasUsageAccess(context)) return emptyList()
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return emptyList()
        val end = System.currentTimeMillis()
        val start = end - 24L * 60L * 60L * 1000L
        val stats = try { usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end) } catch (_: Exception) { null } ?: return emptyList()
        val byPkg = mutableMapOf<String, Long>()
        for (s in stats) {
            val pkg = s.packageName ?: continue
            val t = s.totalTimeInForeground
            if (t > (byPkg[pkg] ?: 0L)) byPkg[pkg] = t
        }
        val pm = context.packageManager
        return byPkg.entries
            .filter { (pkg, ms) -> ms >= LIMIT_MS && shouldPromptForPackage(context, pkg, pm) }
            .sortedByDescending { it.value }
            .map { it.key }
    }

    private fun shouldPromptForPackage(context: Context, pkg: String, pm: android.content.pm.PackageManager): Boolean {
        if (pkg == context.packageName) return false
        if (wasPrompted(context, pkg)) return false
        if (AppBlocklist.getUserBlockedPackages(context).contains(pkg)) return false
        if (AppBlocklist.isProtectedPackage(pkg)) return false
        val isChrome = pkg == "com.android.chrome"
        if (AppBlocklist.isAllowlistedPackage(pkg) && !isChrome) return false
        val isSystem = try {
            val info = pm.getApplicationInfo(pkg, 0)
            (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (_: Exception) { false }
        // Prompt for user-installed apps; also include non-protected launchable system apps only if user watched them.
        val watched = watchedPackages(context).contains(pkg)
        if (watched) return !AppBlocklist.isBlocked(context, pkg)
        val hasLaunch = pm.getLaunchIntentForPackage(pkg) != null
        if (isChrome && hasLaunch) return true
        if (isSystem) return false
        return hasLaunch && !AppBlocklist.isBlocked(context, pkg)
    }

    fun limitMinutes(): Long = LIMIT_MS / 60000L
}
