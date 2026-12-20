package com.night.cachecleaner

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.resume

object Cleaner {

    data class Result(
        val ok: Boolean,
        val message: String,
        val freedBytes: Long = 0L,
        val method: String = ""
    )

    enum class ShizukuState { NotRunning, NoPermission, Ready }

    private var service: IUserService? = null

    fun freeBytes(): Long = StatFs(Environment.getDataDirectory().path).availableBytes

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

    fun openUsageSettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            ctx.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun openShizukuSite(ctx: Context) {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun shizukuState(): ShizukuState = try {
        if (!Shizuku.pingBinder()) ShizukuState.NotRunning
        else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) ShizukuState.Ready
        else ShizukuState.NoPermission
    } catch (e: Throwable) {
        ShizukuState.NotRunning
    }

    fun requestShizuku() {
        try {
            Shizuku.requestPermission(100)
        } catch (_: Throwable) {
        }
    }

    // ---------- Shizuku ----------

    private suspend fun getService(ctx: Context): IUserService {
        service?.let { return it }
        val args = Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, UserService::class.java.name)
        ).daemon(false).processNameSuffix("cache").debuggable(false).version(1)

        return withTimeout(8000) {
            suspendCancellableCoroutine { cont ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        val s = IUserService.Stub.asInterface(binder)
                        service = s
                        if (cont.isActive) cont.resume(s)
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        service = null
                    }
                }
                Shizuku.bindUserService(args, conn)
            }
        }
    }

    private suspend fun trimWithShizuku(ctx: Context) {
        getService(ctx).exec("pm trim-caches 999999999999")
    }

    // ---------- StorageManager (Android 8+) ----------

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
            // Asking for less than free space evicts nothing.
            if (target <= free + (1L shl 20)) {
                lastError?.let { throw it }
                return
            }
            try {
                FileOutputStream(tmp).use { out -> sm.allocateBytes(out.fd, target) }
                return
            } catch (e: IOException) {
                lastError = e
                // Message looks like: "Failed to allocate X because only Y allocatable"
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

    suspend fun clean(ctx: Context): Result = withContext(Dispatchers.IO) {
        val before = freeBytes()
        clearOwnCache(ctx)
        var method = ""
        var shizukuError: String? = null

        if (shizukuState() == ShizukuState.Ready) {
            try {
                trimWithShizuku(ctx)
                method = "Shizuku"
            } catch (e: Throwable) {
                shizukuError = e.message
            }
        }

        if (method.isEmpty()) {
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    trimWithStorageManager(ctx)
                    method = "System"
                } catch (e: Throwable) {
                    return@withContext Result(
                        false,
                        "Could not clear cache: ${e.javaClass.simpleName}: ${e.message}" +
                            (shizukuError?.let { "\nShizuku also failed: $it" } ?: "")
                    )
                }
            } else {
                try {
                    ctx.startActivity(
                        Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
                return@withContext Result(
                    false,
                    "Android 7.x needs Shizuku for one-tap cleaning. Opened Storage settings instead."
                )
            }
        }

        delay(600)
        val freed = (freeBytes() - before).coerceAtLeast(0L)
        Result(true, "", freed, method)
    }
}
