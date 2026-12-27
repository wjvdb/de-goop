package com.local.dumbphonedpc

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class UsagePromptWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
    override fun doWork(): Result {
        val pkg = UsageLimitManager.allOverLimitApps(applicationContext).firstOrNull() ?: return Result.success()
        val label = try {
            val pm = applicationContext.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { pkg }
        UsageLimitManager.markPrompted(applicationContext, pkg)
        showPromptNotification(applicationContext, pkg, label)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "usage-prompt-worker"
        private const val CHANNEL_ID = "usage_prompts"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<UsagePromptWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
            // Also run soon so a just-over-limit app can prompt without waiting 15 min.
            val soon = androidx.work.OneTimeWorkRequestBuilder<UsagePromptWorker>()
                .setInitialDelay(1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "$WORK_NAME-soon",
                androidx.work.ExistingWorkPolicy.REPLACE,
                soon
            )
        }

        private fun showPromptNotification(context: Context, pkg: String, label: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "App usage prompts", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val intent = Intent(context, AppManagerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(AppManagerActivity.EXTRA_PROMPT_BLOCK_PACKAGE, pkg)
                putExtra(AppManagerActivity.EXTRA_PROMPT_BLOCK_LABEL, label)
            }
            val pi = PendingIntent.getActivity(
                context, pkg.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        val isChrome = pkg == "com.android.chrome"
        val text = if (isChrome)
            "You used $label for 30+ minutes today. Tap to add a distracting site to Chrome's blocklist, or block the app."
        else
            "You used $label for 30+ minutes today. Tap to choose if you want to block it permanently (2 confirmations)."
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("30 minutes in $label")
            .setContentText(if (isChrome) "Tap to block a distracting site in Chrome." else "That's a lot of time. Tap to choose if you want to block $label permanently.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
            try { nm.notify(2001 + (pkg.hashCode() and 0xffff), n) } catch (_: Exception) {}
        }
    }
}
