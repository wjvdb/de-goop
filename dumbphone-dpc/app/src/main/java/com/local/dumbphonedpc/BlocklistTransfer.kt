package com.local.dumbphonedpc

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Export / import of the custom personal blocklist.
 *
 * Export serializes the personal blocklist — user-blocked apps, watched packages and
 * user-blocked websites — as a single JSON payload. If the payload is too big for one
 * QR code, it is split across multiple QR codes (the same idea as a multi-part 2FA
 * backup export): each part carries an envelope with its index and total.
 *
 * Import is strictly additive: entries already present are kept, and new ones are
 * merged in. Nothing is removed or turned off by an import.
 */
object BlocklistTransfer {
    const val TYPE = "blocklist"
    const val VERSION = 1

    /** Single-QR ceiling for the plain (un-wrapped) payload, and for the base64 chunk. */
    const val MAX_SINGLE_BYTES = 880

    data class Part(val index: Int, val total: Int, val text: String)

    /** The serialized personal blocklist, or "" when it is empty. */
    fun exportJson(context: Context): String {
        val apps = AppBlocklist.getUserBlockedPackages(context).sorted()
        val watched = UsageLimitManager.watchedPackages(context).sorted()
        val websites = ChromePolicyManager.getUserBlockedDomains(context).sorted()
        if (apps.isEmpty() && watched.isEmpty() && websites.isEmpty()) return ""
        val json = JSONObject()
        json.put("t", TYPE)
        json.put("v", VERSION)
        json.put("a", JSONArray(apps))
        json.put("w", JSONArray(watched))
        json.put("s", JSONArray(websites))
        return json.toString()
    }

    data class Summary(val apps: Int, val watched: Int, val websites: Int) {
        val total get() = apps + watched + websites
    }

    fun summary(context: Context): Summary {
        return Summary(
            AppBlocklist.getUserBlockedPackages(context).size,
            UsageLimitManager.watchedPackages(context).size,
            ChromePolicyManager.getUserBlockedDomains(context).size
        )
    }

    /** The QR codes to show — one, or many for a large list. Empty when nothing to export. */
    fun parts(context: Context): List<Part> {
        val full = exportJson(context)
        if (full.isEmpty()) return emptyList()
        val fullBytes = full.toByteArray(Charsets.UTF_8)
        if (fullBytes.size <= MAX_SINGLE_BYTES) return listOf(Part(1, 1, full))
        val b64 = Base64.encodeToString(fullBytes, Base64.NO_WRAP)
        val chunks = b64.chunked(MAX_SINGLE_BYTES)
        return chunks.mapIndexed { idx, chunk ->
            val envelope = JSONObject()
            envelope.put("t", TYPE)
            envelope.put("v", VERSION)
            envelope.put("parts", chunks.size)
            envelope.put("i", idx + 1)
            envelope.put("d", chunk)
            Part(idx + 1, chunks.size, envelope.toString())
        }
    }

    /**
     * An import-session progress state. Multi-part exports must reach
     * "expected" before the payload can be assembled.
     */
    class ImportSession {
        private val parts = mutableMapOf<Int, String>()
        var expected: Int? = null
            private set
        var lastIndex: Int? = null
            private set

        fun addPart(json: JSONObject): Result<Nothing> {
            val total = json.optInt("parts", 1)
            val index = json.optInt("i", 1)
            expected = total
            if (index < 1 || index > total) return Result.Failure("bad part index")
            val data = json.optString("d", "")
            if (data.isEmpty()) return Result.Failure("missing chunk data")
            parts[index] = data
            lastIndex = index
            if (parts.size < total) {
                return Result.Progress(parts.size, total, index)
            }
            val ordered = (1..total).map { parts[it] ?: return Result.Failure("missing part $it") }
            val full = String(Base64.decode(ordered.joinToString(""), Base64.NO_WRAP), Charsets.UTF_8)
            val parsed = try { JSONObject(full) } catch (_: Exception) { return Result.Failure("malformed payload") }
            return Result.Complete(parsed.getJSONArray("a"), parsed.getJSONArray("w"), parsed.getJSONArray("s"))
        }

        fun reset() {
            parts.clear()
            expected = null
            lastIndex = null
        }

        sealed class Result<out T> {
            class Progress(val scanned: Int, val total: Int, val index: Int) : Result<Nothing>()
            class Complete(val apps: JSONArray, val watched: JSONArray, val websites: JSONArray) : Result<Nothing>()
            class Failure(val reason: String) : Result<Nothing>()
        }
    }

    /** Strictly additive merge. Never removes or un-toggles anything. */
    data class MergeResult(
        val appsAdded: Int,
        val websitesAdded: Int,
        val watchedAdded: Int,
        val ignored: Int
    )

    fun merge(context: Context, apps: JSONArray, watched: JSONArray, websites: JSONArray): MergeResult {
        var appsAdded = 0
        var ignored = 0
        for (i in 0 until apps.length()) {
            val pkg = apps.optString(i)
            if (pkg.isBlank()) continue
            if (AppBlocklist.addPermanentBlock(context, pkg)) appsAdded++ else ignored++
        }
        var websitesAdded = 0
        for (i in 0 until websites.length()) {
            val domain = ChromePolicyManager.addUserBlockedDomain(context, websites.optString(i))
            if (domain != null) websitesAdded++ else ignored++
        }
        var watchedAdded = 0
        for (i in 0 until watched.length()) {
            val pkg = watched.optString(i)
            if (pkg.isBlank()) continue
            val wasWatched = UsageLimitManager.watchedPackages(context).contains(pkg)
            UsageLimitManager.setWatched(context, pkg, true)
            if (!wasWatched) watchedAdded++ else ignored++
        }
        return MergeResult(appsAdded, websitesAdded, watchedAdded, ignored)
    }
}
