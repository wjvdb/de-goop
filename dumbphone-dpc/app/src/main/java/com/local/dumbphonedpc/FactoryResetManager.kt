package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager

object FactoryResetManager {
    const val DEFAULT_TIMEOUT_MS: Long = 168L * 60 * 60 * 1000
    const val WINDOW_MS: Long = 24L * 60 * 60 * 1000
    const val STEP_MS: Long = 24L * 60 * 60 * 1000
    const val PLEAD_MS: Long = 30_000L

    const val PHASE_IDLE = "idle"
    const val PHASE_COUNTDOWN = "countdown"
    const val PHASE_WINDOW = "window"

    private const val PREFS_NAME = "factory_reset"
    private const val KEY_PHASE = "phase"
    private const val KEY_PHASE_END = "phase_end"
    private const val KEY_TIMEOUT_MS = "timeout_ms"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun setTimeLock(context: Context, enabled: Boolean) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = ComponentName(context, DumbphoneDeviceAdminReceiver::class.java)
        try {
            val key = UserManager.DISALLOW_CONFIG_DATE_TIME
            if (dpm.getUserRestrictions(admin).containsKey(key) == enabled) return
            if (enabled) dpm.addUserRestriction(admin, key)
            else dpm.clearUserRestriction(admin, key)
        } catch (_: Exception) {}
    }

    fun timeoutMs(context: Context): Long =
        prefs(context).getLong(KEY_TIMEOUT_MS, DEFAULT_TIMEOUT_MS)

    fun phase(context: Context): String {
        refresh(context)
        return prefs(context).getString(KEY_PHASE, PHASE_IDLE) ?: PHASE_IDLE
    }

    fun phaseEnd(context: Context): Long = prefs(context).getLong(KEY_PHASE_END, 0L)

    fun refresh(context: Context) {
        val now = System.currentTimeMillis()
        val end = prefs(context).getLong(KEY_PHASE_END, 0L)
        if (end == 0L) return
        val phase = prefs(context).getString(KEY_PHASE, PHASE_COUNTDOWN) ?: PHASE_COUNTDOWN
        when {
            phase == PHASE_COUNTDOWN && now >= end -> {
                val windowEnd = end + WINDOW_MS
                if (now < windowEnd) {
                    prefs(context).edit()
                        .putString(KEY_PHASE, PHASE_WINDOW)
                        .putLong(KEY_PHASE_END, windowEnd)
                        .apply()
                    setTimeLock(context, enabled = false)
                } else {
                    reset(context)
                }
            }
            phase == PHASE_WINDOW && now >= end -> reset(context)
            phase == PHASE_COUNTDOWN -> setTimeLock(context, enabled = true)
        }
    }

    fun start(context: Context): Boolean {
        refresh(context)
        if (phase(context) != PHASE_IDLE) return false
        prefs(context).edit()
            .putString(KEY_PHASE, PHASE_COUNTDOWN)
            .putLong(KEY_PHASE_END, System.currentTimeMillis() + timeoutMs(context))
            .apply()
        setTimeLock(context, enabled = true)
        return true
    }

    fun extendTimeout(context: Context): Long {
        refresh(context)
        if (phase(context) == PHASE_IDLE) return timeoutMs(context)
        val newTimeout = timeoutMs(context) + STEP_MS
        prefs(context).edit()
            .putLong(KEY_TIMEOUT_MS, newTimeout)
            .putLong(KEY_PHASE_END, phaseEnd(context) + STEP_MS)
            .apply()
        return newTimeout
    }

    fun canFactoryReset(context: Context): Boolean = phase(context) == PHASE_WINDOW

    fun performFactoryReset(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false
        if (!dpm.isDeviceOwnerApp(context.packageName)) return false
        return try {
            dpm.wipeData(0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun reset(context: Context) {
        prefs(context).edit()
            .putString(KEY_PHASE, PHASE_IDLE)
            .putLong(KEY_PHASE_END, 0L)
            .apply()
        setTimeLock(context, enabled = false)
    }
}
