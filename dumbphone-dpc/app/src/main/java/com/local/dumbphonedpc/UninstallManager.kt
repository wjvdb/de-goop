package com.local.dumbphonedpc

import android.content.Context

/**
 * Uninstall flow for the Device Owner app.
 *
 *  - IDLE: the user can start the uninstall countdown.
 *  - COUNTDOWN: lasts [timeoutMs] (default 24 h). Uninstall is not available yet.
 *  - WINDOW: once the countdown ends, a 24 h window opens in which uninstall can
 *    be started. If the window passes unused, everything resets to IDLE.
 *  - The timeout can only be RAISED (+24 h per press) while the sequence is active
 *    (i.e. before the reset becomes available); lowering is not possible.
 *
 * State persists in app preferences so reboots do not reset the sequence.
 */
object UninstallManager {
    const val DEFAULT_TIMEOUT_MS: Long = 24L * 60 * 60 * 1000
    const val WINDOW_MS: Long = 24L * 60 * 60 * 1000
    const val STEP_MS: Long = 24L * 60 * 60 * 1000

    const val PHASE_IDLE = "idle"
    const val PHASE_COUNTDOWN = "countdown"
    const val PHASE_WINDOW = "window"

    private const val PREFS_NAME = "uninstall"
    private const val KEY_PHASE = "phase"
    private const val KEY_PHASE_END = "phase_end"
    private const val KEY_TIMEOUT_MS = "timeout_ms"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Current timeout duration. Only ever increased via [extendTimeout]. */
    fun timeoutMs(context: Context): Long =
        prefs(context).getLong(KEY_TIMEOUT_MS, DEFAULT_TIMEOUT_MS)

    /** Current phase, advancing time-based transitions first. */
    fun phase(context: Context): String {
        refresh(context)
        return prefs(context).getString(KEY_PHASE, PHASE_IDLE) ?: PHASE_IDLE
    }

    fun phaseEnd(context: Context): Long = prefs(context).getLong(KEY_PHASE_END, 0L)

    /** Advance countdown -> window and window -> idle based on wall-clock time. */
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

    /** Start the countdown from idle. Returns false if a sequence is already active. */
    fun start(context: Context): Boolean {
        refresh(context)
        if (phase(context) != PHASE_IDLE) return false
        prefs(context).edit()
            .putString(KEY_PHASE, PHASE_COUNTDOWN)
            .putLong(KEY_PHASE_END, System.currentTimeMillis() + timeoutMs(context))
            .apply()
        return true
    }

    /**
     * Raise the timeout by one step. Only possible while a sequence is active
     * (before the reset); the duration can never be lowered.
     * Returns the new timeout duration.
     */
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

    fun canUninstall(context: Context): Boolean = phase(context) == PHASE_WINDOW

    /** Back to idle; the uninstall button becomes available again. */
    fun reset(context: Context) {
        prefs(context).edit()
            .putString(KEY_PHASE, PHASE_IDLE)
            .putLong(KEY_PHASE_END, 0L)
            .apply()
    }
}
