package com.night.cachecleaner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.PowerManager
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
 *  1. a node whose text is the "Clear cache" label, and
 *  2. the "Storage" row that leads to that button.
 * It never taps "Clear data / Clear storage" and never confirms any dialog.
 */
class CacheAccessibilityService : AccessibilityService() {

    @Volatile
    private var windowChangedAt = 0L

    @Volatile
    private var lastDump: String? = null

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

    /** Switches the service off again (API 24+) so banking / UPI apps, which refuse to run next to one, keep working. */
    fun switchOff(): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        return try {
            disableSelf()
            true
        } catch (e: Exception) {
            false
        }
    }

    data class Summary(
        val cleared: Int,
        val empty: Int,
        val failed: Int,
        val abort: String?,
        val failedNames: List<String> = emptyList(),
        val failedPkgs: Set<String> = emptySet(),
        val debug: String? = null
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
            if (failed > 0 && debug != null) append("Screen at first failure: ${debug.take(260)}. ")
        }
    }

    private enum class Outcome { Cleared, Nothing, NotFound, TapFailed, NeedsConfirm, Blocked }

    private enum class Press { Done, Dialog, Failed }

    private class Labels(val settingsPkg: String, val clearCache: Set<String>, val storage: Set<String>)

    /** The matched text node plus the node we expect to receive the click. */
    private class Target(val text: AccessibilityNodeInfo, val button: AccessibilityNodeInfo)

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
        var debug: String? = null
        val failedNames = ArrayList<String>()
        val failedPkgs = HashSet<String>()

        // Keep the screen awake while Settings flips through the apps.
        var wakeLock: PowerManager.WakeLock? = null
        try {
            @Suppress("DEPRECATION")
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "cachecleaner:clean")
            wakeLock.acquire(30L * 60L * 1000L)
        } catch (_: Exception) {
        }

        Toast.makeText(applicationContext, "Cleaning... please don't touch the screen", Toast.LENGTH_LONG).show()
        try {
            for ((i, pkg) in pkgs.withIndex()) {
                if (instance == null) {
                    abort = "The accessibility service was turned off."
                    break
                }
                val name = appName(pkg)
                onProgress(i, pkgs.size, name)
                lastDump = null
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
                        failedPkgs += pkg
                        if (debug == null && (outcome == Outcome.NotFound || outcome == Outcome.TapFailed)) debug = lastDump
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
                        Outcome.TapFailed ->
                            "Found the Clear cache button but this phone ignored every kind of tap."
                        else ->
                            "Could not find the Clear cache button on this phone's Settings screens."
                    }
                    break
                }
            }
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Exception) {
            }
            backToApp()
        }
        Summary(cleared, empty, failed, abort, failedNames, failedPkgs, debug)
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
            val target = findTarget(root, l.clearCache, true)
            if (target != null) {
                if (!target.button.isEnabled) {
                    // Greyed out: either really 0 cache, or Settings is still measuring. Wait a bit first.
                    if (disabledSince == 0L) disabledSince = now
                    if (now - disabledSince > DISABLED_GRACE_MS) return Outcome.Nothing
                    delay(POLL_MS)
                    continue
                }
                when (pressClearCache(target, l)) {
                    Press.Done -> return Outcome.Cleared
                    Press.Dialog -> return Outcome.NeedsConfirm
                    Press.Failed -> {
                        lastDump = "[button found, tap ignored] " + dumpScreen(rootInActiveWindow)
                        return Outcome.TapFailed
                    }
                }
            }

            // 2) Otherwise open the Storage row
            if (now - storageClickedAt > STORAGE_RETRY_MS) {
                val entry = findTarget(root, l.storage, false)?.button ?: findStorageHeuristic(root)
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
        val r = rootInActiveWindow
        lastDump = (if (r != null && r.packageName?.toString() != l.settingsPkg) "[${r.packageName}] " else "") + dumpScreen(r)
        return Outcome.NotFound
    }

    /**
     * Presses "Clear cache" and checks that Settings really greyed it out. Tries, in order:
     * the button, its text view, a clickable parent, and finally a real finger-style tap on its position.
     */
    private suspend fun pressClearCache(t: Target, l: Labels): Press {
        for (attempt in 0 until 4) {
            when (attempt) {
                0 -> t.button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                1 -> t.text.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                2 -> {
                    var p = t.button.parent
                    var d = 0
                    while (p != null && d < 3) {
                        if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) break
                        p = p.parent
                        d++
                    }
                }
                else -> tapAt(t.button)
            }
            delay(CLICK_SETTLE_MS)
            if (confirmDialogShowing()) {
                performGlobalAction(GLOBAL_ACTION_BACK) // dismiss, never confirm
                return Press.Dialog
            }
            val until = SystemClock.uptimeMillis() + VERIFY_MS
            while (SystemClock.uptimeMillis() < until) {
                val r = rootInActiveWindow
                val now = if (r != null && r.packageName?.toString() == l.settingsPkg) findTarget(r, l.clearCache, true) else null
                if (now == null || !now.button.isEnabled) return Press.Done
                delay(POLL_MS)
            }
        }
        return Press.Failed
    }

    /** Real tap at the centre of [node] (API 24+). Skipped if the node is off-screen or under the system bars. */
    private fun tapAt(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        if (!node.isVisibleToUser) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) return false
        val dm = resources.displayMetrics
        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        if (cx < 0f || cx > dm.widthPixels || cy < dm.heightPixels * 0.06f || cy > dm.heightPixels * 0.94f) return false
        return try {
            val path = Path()
            path.moveTo(cx, cy)
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            false
        }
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

    /**
     * Node whose text matches one of [labels] (exactly, or - when [lenient] - starting with it plus a few
     * extra characters). Visible matches win; off-screen ones are accepted too.
     */
    private fun findTarget(root: AccessibilityNodeInfo, labels: Set<String>, lenient: Boolean): Target? {
        var offScreen: Target? = null
        for (label in labels) {
            val hits = root.findAccessibilityNodeInfosByText(label) ?: continue
            for (n in hits) {
                val t = textOf(n) ?: continue
                val ok = t == label || (lenient && t.startsWith(label) && t.length <= label.length + 12)
                if (!ok) continue
                val btn = clickableAncestor(n) ?: (if (lenient) n else null) ?: continue
                val tg = Target(n, btn)
                if (n.isVisibleToUser) return tg
                if (offScreen == null) offScreen = tg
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

    /** Short list of the texts on screen ("*" = clickable), used to diagnose phones we can't handle yet. */
    private fun dumpScreen(root: AccessibilityNodeInfo?): String {
        if (root == null) return "no window"
        val out = ArrayList<String>()

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || out.size >= 16 || depth > 25) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (!t.isNullOrEmpty()) out += t.take(28) + (if (n.isClickable) "*" else "")
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out.joinToString(" | ")
    }

    // ---------- statics ----------

    companion object {
        @Volatile
        var instance: CacheAccessibilityService? = null
            private set

        private const val POLL_MS = 120L
        private const val STEP_TIMEOUT_MS = 12000L
        private const val LAUNCH_TIMEOUT_MS = 3000L
        private const val CLICK_SETTLE_MS = 450L
        private const val DISABLED_GRACE_MS = 1300L
        private const val STORAGE_RETRY_MS = 1200L
        private const val SCROLL_GAP_MS = 450L
        private const val MAX_SCROLLS = 10
        private const val PAGE_SETTLE_MS = 600L
        private const val MAX_STRIKES = 6
        private const val VERIFY_MS = 1100L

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
