package com.night.cachecleaner

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Clears other apps' cache without root/Shizuku by driving the system Settings UI:
 * App info -> Storage -> "Clear cache".
 *
 * Safety: the only things this service ever taps are
 *  1. a node whose text is EXACTLY the "Clear cache" label, and
 *  2. the "Storage" row that leads to that button.
 * It never taps "Clear data / Clear storage" and never confirms any dialog.
 */
class CacheAccessibilityService : AccessibilityService() {

    @Volatile
    private var windowChangedAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowChangedAt = SystemClock.uptimeMillis()
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- public API ----------

    data class Summary(
        val cleared: Int,
        val empty: Int,
        val failed: Int,
        val abort: String?,
        val failedNames: List<String> = emptyList()
    ) {
        fun describe(): String = buildString {
            append("Cleared $cleared app${if (cleared == 1) "" else "s"}")
            if (empty > 0) append(", $empty had nothing to clear")
            if (failed > 0) {
                append(", $failed could not be cleaned")
                if (failedNames.isNotEmpty()) {
                    append(" (${failedNames.take(4).joinToString()}${if (failedNames.size > 4) "..." else ""})")
                }
            }
            append(". ")
            if (abort != null) append("$abort ")
        }
    }

    private enum class Outcome { Cleared, Nothing, NotFound, NeedsConfirm, Blocked }

    private class Labels(val settingsPkg: String, val clearCache: Set<String>, val storage: Set<String>)

    /** Cancellable. Always brings the app back to the front when it ends or is stopped. */
    suspend fun clearCaches(
        pkgs: List<String>,
        onProgress: (index: Int, total: Int, name: String) -> Unit
    ): Summary = withContext(Dispatchers.Main) {
        val labels = buildLabels()
        var cleared = 0
        var empty = 0
        var failed = 0
        var strikes = 0
        var lastFail: Outcome? = null
        var abort: String? = null
        val failedNames = ArrayList<String>()

        Toast.makeText(applicationContext, "Cleaning... please don't touch the screen", Toast.LENGTH_LONG).show()
        try {
            for ((i, pkg) in pkgs.withIndex()) {
                if (instance == null) {
                    abort = "The accessibility service was turned off."
                    break
                }
                val name = appName(pkg)
                onProgress(i, pkgs.size, name)
                val outcome = clearOne(pkg, labels)
                when (outcome) {
                    Outcome.Cleared -> {
                        cleared++
                        strikes = 0
                    }
                    Outcome.Nothing -> {
                        empty++
                        strikes = 0
                    }
                    else -> {
                        failed++
                        failedNames += name
                        strikes = if (outcome == lastFail) strikes + 1 else 1
                        lastFail = outcome
                    }
                }
                if (strikes >= MAX_STRIKES) {
                    abort = when (outcome) {
                        Outcome.Blocked ->
                            "Android blocked opening Settings from the background. Keep the screen on, stay in the app until it starts, and try again."
                        Outcome.NeedsConfirm ->
                            "This phone asks for confirmation before clearing cache. For safety the app never taps confirm buttons."
                        else ->
                            "Could not find the Clear cache button on this phone's Settings screens."
                    }
                    break
                }
            }
        } finally {
            backToApp()
        }
        Summary(cleared, empty, failed, abort, failedNames)
    }

    // ---------- one app ----------

    private suspend fun clearOne(pkg: String, l: Labels): Outcome {
        if (!launchAndWait(pkg)) return Outcome.Blocked

        val end = SystemClock.uptimeMillis() + STEP_TIMEOUT_MS
        var storageClickedAt = 0L
        var pageSince = SystemClock.uptimeMillis()
        var lastScrollAt = 0L
        var fwd = 0
        var back = 0
        var fwdDone = false
        var disabledSince = 0L

        while (SystemClock.uptimeMillis() < end) {
            val root = rootInActiveWindow
            if (root == null || root.packageName?.toString() != l.settingsPkg) {
                delay(POLL_MS)
                continue
            }
            val now = SystemClock.uptimeMillis()

            // 1) Clear cache button visible? (Storage screen, or the app info screen on older Android)
            val cacheBtn = findButton(root, l.clearCache)
            if (cacheBtn != null) {
                if (!cacheBtn.isEnabled) {
                    // Greyed out: either really 0 cache, or Settings is still measuring. Wait a bit first.
                    if (disabledSince == 0L) disabledSince = now
                    if (now - disabledSince > DISABLED_GRACE_MS) return Outcome.Nothing
                    delay(POLL_MS)
                    continue
                }
                if (cacheBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    delay(CLICK_SETTLE_MS)
                    if (confirmDialogShowing()) {
                        performGlobalAction(GLOBAL_ACTION_BACK) // dismiss, never confirm
                        return Outcome.NeedsConfirm
                    }
                    // Success = Settings greys the button out (cache is now 0). Tap once more if it stays enabled.
                    val v0 = SystemClock.uptimeMillis()
                    var retried = false
                    while (SystemClock.uptimeMillis() - v0 < VERIFY_MS) {
                        val r = rootInActiveWindow
                        val b = if (r != null && r.packageName?.toString() == l.settingsPkg) findButton(r, l.clearCache) else null
                        if (b == null || !b.isEnabled) return Outcome.Cleared
                        if (!retried && SystemClock.uptimeMillis() - v0 > 800) {
                            b.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            retried = true
                        }
                        delay(POLL_MS)
                    }
                    return Outcome.Cleared
                }
            }

            // 2) Otherwise open the Storage row
            if (now - storageClickedAt > STORAGE_RETRY_MS) {
                val entry = findButton(root, l.storage) ?: findStorageHeuristic(root)
                if (entry != null && entry.isEnabled && entry.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    storageClickedAt = now
                    // New page: reset scrolling state
                    pageSince = now
                    lastScrollAt = 0L
                    fwd = 0
                    back = 0
                    fwdDone = false
                    delay(POLL_MS * 2)
                    continue
                }
            }

            // 3) Not found: the row/button is probably below the fold (high DPI / big font).
            //    Lists only build visible rows, so scroll down page by page, then back up if needed.
            if (now - pageSince > PAGE_SETTLE_MS && now - lastScrollAt > SCROLL_GAP_MS) {
                lastScrollAt = now
                if (!fwdDone && fwd < MAX_SCROLLS) {
                    if (scrollPage(root, true)) fwd++ else fwdDone = true
                } else if (back < MAX_SCROLLS) {
                    if (scrollPage(root, false)) back++ else back = MAX_SCROLLS
                }
            }
            delay(POLL_MS)
        }
        return Outcome.NotFound
    }

    /** Opens App info for [pkg] and waits until the new Settings window really appeared. */
    private suspend fun launchAndWait(pkg: String): Boolean {
        val t0 = SystemClock.uptimeMillis()
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
            )
        } catch (e: Exception) {
            return false
        }
        val deadline = t0 + LAUNCH_TIMEOUT_MS
        while (windowChangedAt < t0 && SystemClock.uptimeMillis() < deadline) delay(60)
        if (windowChangedAt < t0) return false
        delay(250) // let the new page finish inflating before we read it
        return true
    }

    private fun backToApp() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (_: Exception) {
        }
    }

    private fun appName(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    // ---------- labels (locale-proof: read Settings' own strings) ----------

    private fun buildLabels(): Labels {
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        var settingsPkg = try {
            packageManager.resolveActivity(details, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (e: Exception) {
            null
        }
        if (settingsPkg == null || settingsPkg == "android") settingsPkg = "com.android.settings"

        val cache = HashSet(CLEAR_CACHE_FALLBACK)
        cache += settingsStrings(settingsPkg, listOf("clear_cache_btn_text"))
        val storage = HashSet(STORAGE_FALLBACK)
        storage += settingsStrings(settingsPkg, listOf("storage_settings_for_app", "storage_settings", "storage_label"))
        return Labels(settingsPkg, cache, storage)
    }

    private fun settingsStrings(pkg: String, names: List<String>): Set<String> {
        val out = HashSet<String>()
        try {
            val res = packageManager.getResourcesForApplication(pkg)
            for (n in names) {
                val id = res.getIdentifier(n, "string", pkg)
                if (id != 0) {
                    val s = res.getString(id).trim().lowercase(Locale.ROOT)
                    if (s.isNotEmpty() && !s.contains("%")) out += s
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ---------- node helpers ----------

    private fun textOf(n: AccessibilityNodeInfo): String? =
        (n.text ?: n.contentDescription)?.toString()?.trim()?.lowercase(Locale.ROOT)

    /** Nearest clickable node at or above [n] (max 5 levels up). */
    private fun clickableAncestor(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth <= 5) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    /** Clickable node whose text is EXACTLY one of [labels]. Visible matches win; off-screen ones are accepted too. */
    private fun findButton(root: AccessibilityNodeInfo, labels: Set<String>): AccessibilityNodeInfo? {
        var offScreen: AccessibilityNodeInfo? = null
        for (label in labels) {
            val hits = root.findAccessibilityNodeInfosByText(label) ?: continue
            for (n in hits) {
                if (textOf(n) != label) continue
                val btn = clickableAncestor(n) ?: continue
                if (n.isVisibleToUser) return btn
                if (offScreen == null) offScreen = btn
            }
        }
        return offScreen
    }

    /** Last resort for ROMs with unusual wording: short, digit-free text that mentions storage. */
    private fun findStorageHeuristic(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        val t = textOf(n)
        if (t != null && n.isVisibleToUser && looksLikeStorageEntry(t)) {
            val btn = clickableAncestor(n)
            if (btn != null) return btn
        }
        for (i in 0 until n.childCount) {
            val r = findStorageHeuristic(n.getChild(i))
            if (r != null) return r
        }
        return null
    }

    private fun looksLikeStorageEntry(t: String): Boolean =
        t.length in 4..28 &&
            STORAGE_WORDS.any { t.contains(it) } &&
            DANGER_WORDS.none { t.contains(it) } &&
            t.none { it.isDigit() }

    /** Scrolls the biggest scrollable view one page. False when it can't scroll any further in that direction. */
    private fun scrollPage(root: AccessibilityNodeInfo, forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val node = biggestScrollable(root, action) ?: return false
        return node.performAction(action)
    }

    private fun biggestScrollable(root: AccessibilityNodeInfo, action: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1L
        val rect = Rect()

        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isScrollable && n.actionList.any { it.id == action }) {
                n.getBoundsInScreen(rect)
                val area = rect.width().toLong() * rect.height().toLong()
                if (area > bestArea) {
                    bestArea = area
                    best = n
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return best
    }

    private fun confirmDialogShowing(): Boolean {
        val r = rootInActiveWindow ?: return false
        return r.findAccessibilityNodeInfosByViewId("android:id/button1").isNotEmpty()
    }

    // ---------- statics ----------

    companion object {
        @Volatile
        var instance: CacheAccessibilityService? = null
            private set

        private const val POLL_MS = 120L
        private const val STEP_TIMEOUT_MS = 12000L
        private const val LAUNCH_TIMEOUT_MS = 3000L
        private const val CLICK_SETTLE_MS = 400L
        private const val DISABLED_GRACE_MS = 1300L
        private const val STORAGE_RETRY_MS = 1200L
        private const val SCROLL_GAP_MS = 450L
        private const val MAX_SCROLLS = 10
        private const val PAGE_SETTLE_MS = 600L
        private const val MAX_STRIKES = 6
        private const val VERIFY_MS = 2000L

        private val CLEAR_CACHE_FALLBACK = setOf(
            "clear cache", "कैश साफ़ करें", "कैश साफ करें", "कैश हटाएं", "कैश हटाएँ", "कैश मिटाएं",
            "borrar caché", "limpar cache", "vider le cache", "cache leeren", "svuota cache",
            "очистить кэш", "hapus cache", "xóa bộ nhớ đệm", "önbelleği temizle"
        )
        private val STORAGE_FALLBACK = setOf(
            "storage", "storage & cache", "storage and cache", "storage usage",
            "स्टोरेज", "स्टोरेज और कैश", "almacenamiento", "armazenamento", "stockage", "speicher"
        )
        private val STORAGE_WORDS = listOf("storage", "स्टोरेज", "memory usage")
        private val DANGER_WORDS = listOf(
            "clear", "delete", "manage", "reset", "erase", "remove", "uninstall",
            "साफ", "हटा", "मिटा"
        )

        /** True if the user has switched the service on (it may take a moment to connect). */
        fun isEnabled(ctx: Context): Boolean {
            if (instance != null) return true
            val me = ComponentName(ctx, CacheAccessibilityService::class.java)
            var enabled: String? = null
            try {
                enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            } catch (_: Exception) {
            }
            if (enabled.isNullOrEmpty()) return false
            val sp = TextUtils.SimpleStringSplitter(':')
            sp.setString(enabled)
            while (sp.hasNext()) {
                if (ComponentName.unflattenFromString(sp.next()) == me) return true
            }
            return false
        }

        suspend fun awaitInstance(timeoutMs: Long = 2500L): CacheAccessibilityService? {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (instance == null && SystemClock.uptimeMillis() < end) delay(100)
            return instance
        }
    }
}
