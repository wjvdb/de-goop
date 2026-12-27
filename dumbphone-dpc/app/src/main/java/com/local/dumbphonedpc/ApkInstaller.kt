package com.local.dumbphonedpc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One APK file to stream into an install session (base or split). */
data class InstallableApk(val name: String, val url: String, val sha256: String)

private const val MAX_APK_BYTES = 250L * 1024 * 1024  // 250 MB hard cap per file

/** Downloads and silently installs/updates APKs via Device Owner PackageInstaller. */
object ApkInstaller {

    /** Single-APK install (DPC self-update and simple managed APKs). */
    suspend fun downloadAndInstall(
        context: Context,
        downloadUrl: String,
        packageName: String,
        expectedSha256: String,
        onProgress: (String) -> Unit
    ) = downloadAndInstall(
        context = context,
        packageName = packageName,
        files = listOf(InstallableApk("base.apk", downloadUrl, expectedSha256)),
        onProgress = onProgress
    )

    /** @param allowUnverified only true when the operator explicitly confirmed installing without a checksum */
    suspend fun downloadAndInstall(
        context: Context,
        packageName: String,
        files: List<InstallableApk>,
        onProgress: (String) -> Unit,
        allowUnverified: Boolean = false
    ) = downloadAndInstallCheck(context, packageName, files, onProgress, allowUnverified)

    /**
     * Downloads one or more APKs (a base + its config splits) and installs them in a single
     * PackageInstaller session. Checksummed installs (managed apps) verify SHA-256 before
     * commit; unverified installs (explicit operator confirmation) stream the APK exactly like
     * the original single-path flow — no scheme check or size cap — and are NOT verified.
     */
    private suspend fun downloadAndInstallCheck(
        context: Context,
        packageName: String,
        files: List<InstallableApk>,
        onProgress: (String) -> Unit,
        allowUnverified: Boolean
    ) = withContext(Dispatchers.IO) {
        require(files.isNotEmpty()) { "No APK files to install" }
        val appContext = context.applicationContext
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            if (packageName.isNotBlank()) {
                setAppPackageName(packageName)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)

        try {
            files.forEachIndexed { index, file ->
                if (!allowUnverified) {
                    // Checksummed installs (managed apps) stay fail-closed.
                    require(file.sha256.isNotBlank()) {
                        "Refusing to install ${file.name}: no expected SHA-256 provided. " +
                            "The artifact is unverified and the device owner must confirm the install explicitly."
                    }
                    val source = URL(file.url)
                    val isHttps = source.protocol.lowercase() == "https"
                    val isLan = source.protocol.lowercase() == "http" &&
                        source.host?.let { host ->
                            Regex("10\\.\\d+\\.\\d+\\.\\d+|192\\.168\\.\\d+\\.\\d+|172\\.(1[6-9]|2[0-9]|3[01])\\.\\d+\\.\\d+|127\\.\\d+\\.\\d+\\.\\d+").matches(host)
                        } == true
                    require(isHttps || isLan) {
                        "Refusing to install from non-HTTPS source: ${file.url}"
                    }
                }

                withContext(Dispatchers.Main) {
                    onProgress(if (files.size == 1) "Connecting..." else "Connecting (${index + 1}/${files.size})...")
                }
                val connection = URL(file.url).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 60000
                connection.requestMethod = "GET"

                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP ${connection.responseCode} fetching ${file.name}")
                }

                val totalBytes = connection.contentLengthLong
                if (!allowUnverified && totalBytes > MAX_APK_BYTES) {
                    throw IllegalStateException("APK too large: ${totalBytes / 1048576} MB exceeds ${MAX_APK_BYTES / 1048576} MB cap")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                var lastPercent = -1

                connection.inputStream.use { input ->
                    session.openWrite(file.name, 0, totalBytes).use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            copied += read
                            if (!allowUnverified && copied > MAX_APK_BYTES) {
                                throw IllegalStateException("APK too large: exceeds ${MAX_APK_BYTES / 1048576} MB cap")
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            if (totalBytes > 0) {
                                val percent = ((copied * 100) / totalBytes).toInt()
                                if (percent != lastPercent && (percent % 5 == 0 || percent == 100)) {
                                    lastPercent = percent
                                    withContext(Dispatchers.Main) {
                                        val prefix =
                                            if (files.size == 1) "Downloading" else "${file.name}: downloading"
                                        onProgress("$prefix $percent%...")
                                    }
                                }
                            }
                        }
                        session.fsync(output)
                    }
                }

                if (file.sha256.isNotBlank()) {
                    val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualHex.equals(file.sha256, ignoreCase = true)) {
                        throw SecurityException("APK SHA-256 mismatch for ${file.name}")
                    }
                } else {
                    // Only reachable when allowUnverified was explicitly set by the operator.
                    withContext(Dispatchers.Main) {
                        onProgress("${file.name}: UNSIGNED (unverified) — proceeding")
                    }
                }
            }

            withContext(Dispatchers.Main) { onProgress("Installing...") }
            // The system confirmation gate is blocked by our own DISALLOW_INSTALL_UNKNOWN_SOURCES
            // restriction; lift it for the duration of this DPC-initiated session. The result
            // receiver restores it no matter how the install ends.
            DumbphoneDeviceAdminReceiver.liftUnknownSourcesRestriction(appContext)
            val resultIntent = Intent(appContext, InstallResultReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                sessionId,
                resultIntent,
                flags
            )
            session.commit(pendingIntent.intentSender)
        } catch (t: Throwable) {
            try {
                session.abandon()
                DumbphoneDeviceAdminReceiver.restoreUnknownSourcesRestriction(appContext)
            } catch (_: Exception) {}
            throw t
        } finally {
            try {
                session.close()
            } catch (_: Exception) {}
        }
    }
}
