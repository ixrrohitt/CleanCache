package com.night.cachecleaner

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for a newer build. Releases are tagged v2.0.<run number> by the workflow and the app's
 * versionName is 2.0.<run number> too, so "newer" = bigger last number.
 */
object Updater {
    private const val API = "https://api.github.com/repos/ixrrohitt/CleanCache/releases/latest"

    data class Info(val tag: String, val apkUrl: String)

    private fun lastNumber(s: String?): Int =
        Regex("(\\d+)\\D*$").find(s ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Returns the newer release, or null when up to date / offline / anything goes wrong. */
    suspend fun check(ctx: Context): Info? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val installed = lastNumber(ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName)
            conn = (URL(API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CacheCleaner")
            }
            if (conn.responseCode != 200) return@withContext null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            if (lastNumber(tag) <= installed) return@withContext null

            val assets = json.optJSONArray("assets") ?: return@withContext null
            var apk: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    apk = a.optString("browser_download_url")
                    break
                }
            }
            if (apk.isNullOrEmpty()) null else Info(tag, apk)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
