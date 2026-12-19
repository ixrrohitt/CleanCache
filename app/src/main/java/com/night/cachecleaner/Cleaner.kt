package com.night.cachecleaner

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

object Cleaner {

    private var service: IUserService? = null

    private fun freeBytes(): Long =
        StatFs(Environment.getDataDirectory().path).availableBytes

    private fun fmt(bytes: Long): String {
        val b = if (bytes < 0) 0 else bytes
        return "%.1f MB".format(b / 1024.0 / 1024.0)
    }

    // ---------- Shizuku (Method 2) ----------

    /** 0 = not running, 1 = running but no permission, 2 = ready */
    private fun shizukuState(): Int = try {
        if (!Shizuku.pingBinder()) 0
        else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) 2
        else 1
    } catch (e: Throwable) {
        0
    }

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
        val s = getService(ctx)
        s.exec("pm trim-caches 999999999999")
    }

    // ---------- StorageManager (Method 1, Android 8+) ----------

    private fun trimWithStorageManager(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) throw UnsupportedOperationException("Needs Android 8+")
        val sm = ctx.getSystemService(StorageManager::class.java)
        val dir = ctx.cacheDir
        val uuid = sm.getUuidForPath(dir)
        val allocatable = sm.getAllocatableBytes(uuid)
        val tmp = File(dir, "trim.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                sm.allocateBytes(out.fd, allocatable)
            }
        } finally {
            tmp.delete()
        }
    }

    // ---------- Entry point ----------

    suspend fun clean(ctx: Context): String = withContext(Dispatchers.IO) {
        val before = freeBytes()
        var method: String
        var note = ""

        val state = shizukuState()
        if (state == 1) {
            try { Shizuku.requestPermission(100) } catch (_: Throwable) {}
            note = "\nShizuku detected - grant permission, then tap Clean again for the deepest clean."
        }

        try {
            if (state == 2) {
                trimWithShizuku(ctx)
                method = "Shizuku (pm trim-caches)"
            } else if (Build.VERSION.SDK_INT >= 26) {
                trimWithStorageManager(ctx)
                method = "StorageManager"
            } else {
                openStorageSettings(ctx)
                return@withContext "Android 7 or older: opened system Storage settings.\nInstall Shizuku for one-tap cleaning."
            }
        } catch (e: Throwable) {
            return@withContext "Failed: ${e.javaClass.simpleName}: ${e.message}$note"
        }

        delay(500)
        val freed = freeBytes() - before
        "Done via $method\nFreed: ${fmt(freed)}$note"
    }

    private fun openStorageSettings(ctx: Context) {
        val i = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}
