package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context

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
                } else {
                    reset(context)
                }
            }
            phase == PHASE_WINDOW && now >= end -> reset(context)
        }
    }

    fun start(context: Context): Boolean {
        refresh(context)
        if (phase(context) != PHASE_IDLE) return false
        prefs(context).edit()
            .putString(KEY_PHASE, PHASE_COUNTDOWN)
            .putLong(KEY_PHASE_END, System.currentTimeMillis() + timeoutMs(context))
            .apply()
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
    }
}
