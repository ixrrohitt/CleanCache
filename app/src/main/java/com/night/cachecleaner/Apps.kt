package com.night.cachecleaner

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppItem(
    val pkg: String,
    val label: String,
    val icon: ImageBitmap?,
    val cacheBytes: Long // -1 = unknown
)

@RequiresApi(26)
private fun cacheOf(ssm: StorageStatsManager, ai: ApplicationInfo): Long = try {
    ssm.queryStatsForPackage(ai.storageUuid, ai.packageName, Process.myUserHandle()).cacheBytes
} catch (e: Exception) {
    -1L
}

suspend fun loadApps(ctx: Context, withSizes: Boolean): List<AppItem> = withContext(Dispatchers.IO) {
    val pm = ctx.packageManager
    val ssm = if (Build.VERSION.SDK_INT >= 26 && withSizes)
        ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
    else null

    pm.getInstalledApplications(0)
        .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        .map { ai ->
            val cache = if (ssm != null && Build.VERSION.SDK_INT >= 26) cacheOf(ssm, ai) else -1L
            val icon = try {
                ai.loadIcon(pm).toBitmap(96, 96).asImageBitmap()
            } catch (e: Exception) {
                null
            }
            AppItem(ai.packageName, ai.loadLabel(pm).toString(), icon, cache)
        }
        .sortedWith(compareByDescending<AppItem> { it.cacheBytes }.thenBy { it.label.lowercase() })
}
