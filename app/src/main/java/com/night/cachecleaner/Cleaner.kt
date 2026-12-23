package com.night.cachecleaner

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object Cleaner {

    data class Result(
        val ok: Boolean,
        val message: String,
        val freedBytes: Long = 0L,
        val method: String = ""
    )

    private val SAFE_PKG = Regex("^[A-Za-z0-9._]+$")
    private const val RETRY_MIN = 1L * 1024 * 1024 // apps still above this after pass 1 get a second pass

    fun freeBytes(): Long = StatFs(Environment.getDataDirectory().path).availableBytes

    // ---------- links / settings ----------

    private fun launch(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    fun openUrl(ctx: Context, url: String) {
        launch(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    fun openUsageSettings(ctx: Context) {
        val specific = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        if (!launch(ctx, specific)) launch(ctx, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    }

    fun openAccessibilitySettings(ctx: Context) {
        launch(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** Android 13+: sideloaded apps need "Allow restricted settings" here before the accessibility switch works. */
    fun openAppInfo(ctx: Context) {
        launch(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    }

    // ---------- permissions ----------

    @Suppress("DEPRECATION")
    fun hasUsageAccess(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        } else {
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun hasAccessibility(ctx: Context): Boolean = CacheAccessibilityService.isEnabled(ctx)

    // ---------- StorageManager (fast but weak, Android 8+) ----------

    @RequiresApi(26)
    private fun trimWithStorageManager(ctx: Context) {
        val sm = ctx.getSystemService(StorageManager::class.java)
        val dir = ctx.cacheDir.apply { mkdirs() }
        val uuid = sm.getUuidForPath(dir)
        val free = freeBytes()
        var target = sm.getAllocatableBytes(uuid)
        val tmp = File(dir, "trim.tmp")
        var lastError: IOException? = null

        for (attempt in 0 until 8) {
            if (target <= free + (1L shl 20)) {
                lastError?.let { throw it }
                return
            }
            try {
                FileOutputStream(tmp).use { out -> sm.allocateBytes(out.fd, target) }
                return
            } catch (e: IOException) {
                lastError = e
                val only = Regex("only (\\d+) allocatable")
                    .find(e.message ?: "")?.groupValues?.get(1)?.toLongOrNull()
                target = if (only != null && only < target) only - 4096 else target / 2
            } finally {
                tmp.delete()
            }
        }
        throw lastError ?: IOException("allocation failed")
    }

    private fun clearOwnCache(ctx: Context) {
        ctx.cacheDir?.listFiles()?.forEach { it.deleteRecursively() }
        ctx.externalCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
    }

    // ---------- entry point ----------

    /**
     * Pass 1 (Android 8+): ask the system to free space, which trims many caches instantly.
     * Pass 2: accessibility service opens each app's Storage page and taps "Clear cache".
     * Cancelling the calling coroutine stops pass 2 cleanly.
     */
    suspend fun clean(ctx: Context, pkgs: List<String>, onStatus: (String) -> Unit): Result =
        withContext(Dispatchers.IO) {
            val app = ctx.applicationContext
            val before = freeBytes()
            clearOwnCache(app)
            val methods = mutableListOf<String>()
            var note = ""
            var offNote = ""

            if (Build.VERSION.SDK_INT >= 26) {
                onStatus("Asking Android to free space...")
                try {
                    trimWithStorageManager(app)
                    methods += "System"
                } catch (e: Exception) {
                    note += "System trim skipped (${e.javaClass.simpleName}). "
                }
            }

            if (CacheAccessibilityService.isEnabled(app)) {
                val svc = CacheAccessibilityService.awaitInstance()
                if (svc == null) {
                    note += "Accessibility service is not connected yet. Switch it off and on again in Settings. "
                } else {
                    try {
                        // Every app that still holds any cache (unknown size = try anyway).
                        val targets = pkgs.filter {
                            it != app.packageName && SAFE_PKG.matches(it) && cacheBytesOf(app, it) != 0L
                        }
                        if (targets.isNotEmpty()) {
                            val s1 = svc.clearCaches(targets) { i, total, name ->
                                onStatus("Clearing ${i + 1}/$total: $name")
                            }
                            note += s1.describe()

                            // Second pass: anything still holding cache (running apps rewrite some).
                            if (s1.abort == null) {
                                val left = targets.filter { it !in s1.failedPkgs && cacheBytesOf(app, it) > RETRY_MIN }
                                if (left.isNotEmpty()) {
                                    val s2 = svc.clearCaches(left) { i, total, name ->
                                        onStatus("Second pass ${i + 1}/$total: $name")
                                    }
                                    note += "Second pass: ${s2.describe()}"
                                }
                            }
                        }
                    } finally {
                        // Payment apps block themselves while any accessibility service is on.
                        offNote = if (svc.switchOff()) "Accessibility was switched off again so payment apps keep working. "
                        else "Switch Cache Cleaner OFF in Accessibility settings so payment apps work. "
                    }
                    methods += "Accessibility"
                }
            } else {
                note += "Turn on the Cache Cleaner accessibility service for a full clean. "
            }

            note += offNote
            if (methods.isEmpty()) {
                return@withContext Result(false, note.ifBlank { "Nothing could be cleaned." })
            }

            delay(400)
            Result(true, note, (freeBytes() - before).coerceAtLeast(0L), methods.joinToString(" + "))
        }
}
