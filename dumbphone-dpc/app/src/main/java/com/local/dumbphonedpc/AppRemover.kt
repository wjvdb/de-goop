package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log

/**
 * Removes packages the device policy disallows from the device.
 *
 * The three rules:
 *  - **User-installed apps are uninstalled** — removed completely from storage, which is
 *    what makes the blocklist mean something: hiding an app only hides it.
 *  - **System packages cannot be uninstalled** (the platform refuses, and forcing it strips
 *    updates and wipes data) — they are suspended only, which fully blocks them.
 *  - **Hide-only apps** (Chrome, the System WebView provider) are hidden — unsuspending Chrome
 *    breaks WebView for every app, so it is never suspended or uninstalled.
 *
 * Removal is performed by [PackageInstaller.uninstall] and completes asynchronously; the
 * result is reported by [PackageRemovalReceiver], which falls back to the same ladder if the
 * uninstall is refused or the app survives it. Emulates drawbridge's AppBlocker.
 */
object AppRemover {
    private const val TAG = "AppRemover"

    enum class Action { NONE, UNINSTALLED, HIDDEN, SUSPENDED, FAILED }

    /** Does the device carry this package at all, hidden or not? */
    fun isInstalled(context: Context, packageName: String): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
    }.isSuccess

    /**
     * True for packages the platform refuses to uninstall.
     *
     * `MATCH_UNINSTALLED_PACKAGES` is load-bearing: a hidden package is absent from an
     * ordinary lookup, so without this flag a hidden system app reads as an ordinary app and
     * the uninstall path removes it — an update-stripped, data-wiped system package.
     */
    fun isSystemPackage(context: Context, packageName: String): Boolean = try {
        val info = context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (_: Exception) {
        false
    }

    /**
     * Removes [packageName] per [isInstalled] / [isSystemPackage] / the hide-only set.
     * Removal follows the sweep, so a package that policy disallows goes as soon as it is seen.
     */
    fun remove(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packageName: String): Action {
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            Log.w(TAG, "Not device owner; cannot remove $packageName")
            return Action.FAILED
        }
        if (packageName == context.packageName) return Action.NONE
        if (!isInstalled(context, packageName)) return Action.NONE
        if (AppBlocklist.isProtectedPackage(packageName)) return Action.NONE

        if (AppBlocklist.isHideOnlyPackage(packageName)) {
            return hideChrome(context, dpm, admin, packageName)
        }
        if (isSystemPackage(context, packageName)) {
            return suspendOnly(context, dpm, admin, packageName)
        }
        return uninstall(context, dpm, admin, packageName)
    }

    private fun hideChrome(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packageName: String): Action {
        try {
            dpm.setPackagesSuspended(admin, arrayOf(packageName), false)
        } catch (_: Exception) {}
        val accepted = runCatching { dpm.setApplicationHidden(admin, packageName, true) }
            .onFailure { Log.e(TAG, "Could not hide $packageName", it) }
            .getOrDefault(false)
        return if (accepted && runCatching { dpm.isApplicationHidden(admin, packageName) }.getOrDefault(false)) {
            Action.HIDDEN
        } else {
            Log.w(TAG, "The platform refused to hide $packageName")
            Action.FAILED
        }
    }

    private fun suspendOnly(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packageName: String): Action {
        val refused = runCatching { dpm.setPackagesSuspended(admin, arrayOf(packageName), true) }
            .onFailure { Log.e(TAG, "Could not suspend $packageName", it) }
            .getOrNull()
        return if (refused != null && refused.isEmpty() && runCatching { dpm.isPackageSuspended(admin, packageName) }.getOrDefault(false)) {
            Action.SUSPENDED
        } else {
            Log.w(TAG, "$packageName could not be suspended; it stays usable")
            Action.FAILED
        }
    }

    private fun uninstall(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packageName: String): Action {
        return try {
            context.packageManager.packageInstaller.uninstall(
                packageName,
                PackageRemovalReceiver.pendingIntent(context, packageName).intentSender,
            )
            Action.UNINSTALLED
        } catch (e: Exception) {
            Log.e(TAG, "Could not start uninstall of $packageName", e)
            hideOrSuspend(context, dpm, admin, packageName)
        }
    }

    /**
     * Hides [packageName], then suspends it, if either refuses. Used when the uninstall is
     * refused or the app survives it. Never issues an uninstall, so it cannot recurse.
     * Never hides a system package — hiding makes features vanish silently.
     */
    fun hideOrSuspend(context: Context, dpm: DevicePolicyManager, admin: ComponentName, packageName: String): Action {
        if (!isInstalled(context, packageName)) return Action.NONE
        if (isSystemPackage(context, packageName)) return suspendOnly(context, dpm, admin, packageName)

        val accepted = runCatching { dpm.setApplicationHidden(admin, packageName, true) }
            .onFailure { Log.e(TAG, "Could not hide $packageName", it) }
            .getOrDefault(false)
        if (accepted && runCatching { dpm.isApplicationHidden(admin, packageName) }.getOrDefault(false)) {
            return Action.HIDDEN
        }
        Log.w(TAG, "The platform refused to hide $packageName; suspending it instead")
        val refused = runCatching { dpm.setPackagesSuspended(admin, arrayOf(packageName), true) }
            .onFailure { Log.e(TAG, "Could not suspend $packageName", it) }
            .getOrNull()
        return if (refused != null && refused.isEmpty() && runCatching { dpm.isPackageSuspended(admin, packageName) }.getOrDefault(false)) {
            Action.SUSPENDED
        } else {
            Log.w(TAG, "$packageName could be neither hidden nor suspended; it stays usable")
            Action.FAILED
        }
    }
}
