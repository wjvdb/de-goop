package com.local.dumbphonedpc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Fetches the latest de-goop release metadata from GitHub for self-update. */
object GitHubUpdate {
    private const val INFO_URL =
        "https://github.com/wjvdb/de-goop/releases/latest/download/dumbphone-dpc-update-info.json"
    private const val APK_URL =
        "https://github.com/wjvdb/de-goop/releases/latest/download/dumbphone-dpc.apk"

    data class Latest(val versionName: String, val versionCode: Long, val sha256: String, val apkUrl: String)

    /** Fetches release metadata, or null if unavailable / no newer release. */
    suspend fun fetchLatest(): Latest? = withContext(Dispatchers.IO) {
        return@withContext try {
            val conn = URL(INFO_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "DumbphoneMDM/1.0")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val versionCode = json.optLong("versionCode", -1L)
                val sha256 = json.optString("sha256", "")
                Latest(
                    versionName = json.optString("versionName", ""),
                    versionCode = versionCode,
                    sha256 = sha256,
                    apkUrl = json.optString("apkUrl", APK_URL)
                ).takeIf { it.versionCode > 0 && it.sha256.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }
}
