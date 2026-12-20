package com.night.cachecleaner

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

data class AppItem(
    val pkg: String,
    val label: String,
    val cacheBytes: Long // -1 = unknown
)

@RequiresApi(26)
private fun queryCache(ssm: StorageStatsManager, pm: PackageManager, pkg: String): Long = try {
    val ai = pm.getApplicationInfo(pkg, 0)
    ssm.queryStatsForPackage(ai.storageUuid, pkg, Process.myUserHandle()).cacheBytes
} catch (e: Exception) {
    -1L
}

private fun storageStats(ctx: Context, enabled: Boolean): StorageStatsManager? =
    if (Build.VERSION.SDK_INT >= 26 && enabled)
        ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
    else null

fun cacheBytesOf(ctx: Context, pkg: String): Long {
    val ssm = storageStats(ctx, true) ?: return -1L
    return if (Build.VERSION.SDK_INT >= 26) queryCache(ssm, ctx.packageManager, pkg) else -1L
}

private fun sortApps(list: List<AppItem>) =
    list.sortedWith(compareByDescending<AppItem> { it.cacheBytes }.thenBy { it.label.lowercase() })

/** Fast parallel scan. Icons are NOT loaded here (see IconCache) to keep this quick. */
suspend fun loadApps(ctx: Context, withSizes: Boolean): List<AppItem> = coroutineScope {
    val pm = ctx.packageManager
    val ssm = storageStats(ctx, withSizes)
    val installed = pm.getInstalledApplications(0)

    val items = installed.map { ai ->
        async(Dispatchers.IO) {
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val updatedSystem = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val launchable = pm.getLaunchIntentForPackage(ai.packageName) != null
            // Pure system apps are skipped. Updated system apps with an icon (Chrome, YouTube, Gmail, Photos...)
            // are kept because they do hold big caches.
            if (isSystem && !(updatedSystem && launchable)) null
            else {
                val cache = if (ssm != null && Build.VERSION.SDK_INT >= 26)
                    queryCache(ssm, pm, ai.packageName) else -1L
                if (!launchable && cache <= 0L) null
                else AppItem(ai.packageName, ai.loadLabel(pm).toString(), cache)
            }
        }
    }.awaitAll().filterNotNull()

    sortApps(items)
}

/** Re-measure cache sizes of already-known apps (no label/icon work). */
suspend fun refreshSizes(ctx: Context, apps: List<AppItem>): List<AppItem> = coroutineScope {
    val pm = ctx.packageManager
    val ssm = storageStats(ctx, true)
    val items = apps.map { a ->
        async(Dispatchers.IO) {
            val c = if (ssm != null && Build.VERSION.SDK_INT >= 26) queryCache(ssm, pm, a.pkg) else -1L
            a.copy(cacheBytes = c)
        }
    }.awaitAll()
    sortApps(items)
}

object IconCache {
    private val lru = LruCache<String, ImageBitmap>(250)

    fun peek(pkg: String): ImageBitmap? = lru.get(pkg)

    fun load(ctx: Context, pkg: String): ImageBitmap? {
        lru.get(pkg)?.let { return it }
        return try {
            val bmp = ctx.packageManager.getApplicationIcon(pkg).toBitmap(88, 88).asImageBitmap()
            lru.put(pkg, bmp)
            bmp
        } catch (e: Exception) {
            null
        }
    }
}
