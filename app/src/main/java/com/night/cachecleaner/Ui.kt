package com.night.cachecleaner

import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

// ---------- palette (Soft UI) ----------
private val Bg = Color(0xFFE9EEF6)
private val BgTop = Color(0xFFF4F7FC)
private val Surface = Color(0xFFF3F6FB)
private val Track = Color(0xFFDDE3EE)
private val Ink = Color(0xFF2A3147)
private val Muted = Color(0xFF7D879C)
private val Accent1 = Color(0xFF6C7BFF)
private val Accent2 = Color(0xFF8B5CF6)
private val Good = Color(0xFF2FBF8F)
private val Warn = Color(0xFFE89B0C)
private val Bad = Color(0xFFE5566D)

private const val GITHUB = "https://github.com/ixrrohitt"
private const val CLEAN_LIMIT = 5L shl 20 // below 5 MB left counts as "all clean"

enum class Phase { Idle, Cleaning, Done }
enum class Tone { Good, Warn, Bad }

fun fmtSize(bytes: Long): String {
    val v = if (bytes < 0) 0L else bytes
    return when {
        v >= (1L shl 30) -> String.format(Locale.US, "%.2f GB", v / 1073741824.0)
        v >= (1L shl 20) -> String.format(Locale.US, "%.1f MB", v / 1048576.0)
        v >= 1024 -> String.format(Locale.US, "%d KB", v / 1024)
        else -> "0 KB"
    }
}

/** Soft card with shadow. Use only for a handful of big elements (shadows are costly in long lists). */
private fun Modifier.soft(radius: Dp = 24.dp, elevation: Dp = 12.dp, fill: Color = Surface): Modifier {
    val shape = RoundedCornerShape(radius)
    return this
        .shadow(elevation, shape, ambientColor = Color(0xFF9FAAC2), spotColor = Color(0xFF8F9BB5))
        .clip(shape)
        .background(fill)
        .border(1.dp, Brush.linearGradient(listOf(Color.White, Color(0x22FFFFFF))), shape)
}

/** Cheap flat card for list rows: no shadow, so scrolling stays smooth. */
private fun Modifier.flat(radius: Dp = 20.dp): Modifier {
    val shape = RoundedCornerShape(radius)
    return this
        .clip(shape)
        .background(Surface)
        .border(1.dp, Color.White.copy(alpha = 0.85f), shape)
}

// ---------- root ----------
@Composable
fun App(tick: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var refresh by remember { mutableIntStateOf(0) }
    val usage = remember(tick, refresh) { Cleaner.hasUsageAccess(ctx) }
    val a11y = remember(tick, refresh) { Cleaner.hasAccessibility(ctx) }
    var pendingClean by rememberSaveable { mutableStateOf(false) }

    var skipped by rememberSaveable { mutableStateOf(false) }
    var apps by remember { mutableStateOf(emptyList<AppItem>()) }
    var loading by remember { mutableStateOf(true) }
    var phase by remember { mutableStateOf(Phase.Idle) }
    var freed by remember { mutableLongStateOf(0L) }
    var remaining by remember { mutableLongStateOf(0L) }
    var status by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var tone by remember { mutableStateOf(Tone.Good) }
    var job by remember { mutableStateOf<Job?>(null) }
    var update by remember { mutableStateOf<Updater.Info?>(null) }

    LaunchedEffect(Unit) { update = Updater.check(ctx) }

    // Reload the app list only when usage access changes (not on every resume).
    LaunchedEffect(usage) {
        loading = true
        apps = loadApps(ctx, usage)
        loading = false
    }

    // Accessibility stays OFF between cleanings on purpose, so only usage access is asked for up front.
    val needOnboarding = !skipped && Build.VERSION.SDK_INT >= 26 && !usage

    fun startClean() {
        if (phase == Phase.Cleaning) return
        phase = Phase.Cleaning
        message = null
        status = "Starting..."
        job = scope.launch {
            try {
                val t0 = System.currentTimeMillis()
                val known = usage && Build.VERSION.SDK_INT >= 26
                val before = apps.sumOf { it.cacheBytes.coerceAtLeast(0L) }

                val r = Cleaner.clean(ctx, apps.map { it.pkg }) { status = it }

                status = "Verifying..."
                val fresh = if (apps.isEmpty()) loadApps(ctx, usage) else refreshSizes(ctx, apps)
                val after = fresh.sumOf { it.cacheBytes.coerceAtLeast(0L) }

                val elapsed = System.currentTimeMillis() - t0
                if (elapsed < 1500) delay(1500 - elapsed)
                apps = fresh

                if (!r.ok) {
                    message = r.message
                    tone = Tone.Bad
                    phase = Phase.Idle
                } else {
                    val cleared = if (known) (before - after).coerceAtLeast(0L) else r.freedBytes
                    freed = cleared
                    remaining = if (known) after else 0L
                    when {
                        !known -> {
                            message = r.message + "Done via ${r.method}. Allow usage access to verify the result."
                            tone = Tone.Warn
                        }
                        after <= CLEAN_LIMIT -> {
                            message = r.message + "Verified: only ${fmtSize(after)} cache left."
                            tone = Tone.Good
                        }
                        else -> {
                            message = r.message + "Cleared ${fmtSize(cleared)}. ${fmtSize(after)} is left " +
                                "(running apps rewrite their cache). Tap Clean Again if you want another pass."
                            tone = Tone.Warn
                        }
                    }
                    phase = Phase.Done
                }
                delay(700)
                refresh++
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    apps = refreshSizes(ctx, apps)
                    message = "Stopped."
                    tone = Tone.Warn
                    phase = Phase.Idle
                }
                throw e
            } catch (e: Throwable) {
                message = "Something went wrong: ${e.javaClass.simpleName}: ${e.message}"
                tone = Tone.Bad
                phase = Phase.Idle
            }
        }
    }

    // Came back from the accessibility settings with the service on: start the clean that was waiting.
    LaunchedEffect(a11y) {
        if (a11y && pendingClean) {
            pendingClean = false
            startClean()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(BgTop, Bg)))
            .systemBarsPadding()
    ) {
        if (needOnboarding) {
            PermissionScreen(
                usage = usage,
                a11y = a11y,
                onUsage = { Cleaner.openUsageSettings(ctx) },
                onAccessibility = { Cleaner.openAccessibilitySettings(ctx) },
                onAppInfo = { Cleaner.openAppInfo(ctx) },
                onContinue = { skipped = true }
            )
        } else {
            MainScreen(
                phase = phase,
                apps = apps,
                loading = loading,
                freed = freed,
                remaining = remaining,
                status = status,
                message = message,
                tone = tone,
                usage = usage,
                a11y = a11y,
                onGithub = { Cleaner.openUrl(ctx, GITHUB) },
                onUsage = { Cleaner.openUsageSettings(ctx) },
                onAccessibility = { Cleaner.openAccessibilitySettings(ctx) },
                onClean = {
                    if (a11y) startClean()
                    else {
                        pendingClean = true
                        Toast.makeText(ctx, "Turn ON Cache Cleaner, then come back. Cleaning starts by itself.", Toast.LENGTH_LONG).show()
                        Cleaner.openAccessibilitySettings(ctx)
                    }
                },
                update = update,
                onUpdate = { update?.let { Cleaner.openUrl(ctx, it.apkUrl) } },
                onStop = { job?.cancel() }
            )
        }
    }
}

// ---------- onboarding ----------
@Composable
private fun PermissionScreen(
    usage: Boolean,
    a11y: Boolean,
    onUsage: () -> Unit,
    onAccessibility: () -> Unit,
    onAppInfo: () -> Unit,
    onContinue: () -> Unit
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Logo(96.dp)
        Spacer(Modifier.height(20.dp))
        Text("Welcome", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Ink)
        Spacer(Modifier.height(6.dp))
        Text(
            "Two quick permissions. No root, no PC, no Shizuku.",
            color = Muted,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp)
        )
        Spacer(Modifier.height(24.dp))

        PermissionCard(
            title = "Accessibility service",
            desc = "Android doesn't let normal apps clear other apps' cache. This service opens each app's " +
                "Storage screen in Settings and taps \"Clear cache\" for you. It never touches \"Clear data\". " +
                "Open the list, pick Cache Cleaner and turn it on.",
            granted = a11y,
            button = "Open accessibility settings",
            onClick = onAccessibility
        )
        if (!a11y && Build.VERSION.SDK_INT >= 33) {
            Text(
                "Switch greyed out or \"Restricted setting\"? Tap below, then ⋮ (top right) → Allow restricted settings. " +
                    "Then come back and turn the service on.",
                color = Muted,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp)
            )
            SoftButton("Open App info", enabled = true, onClick = onAppInfo, compact = true)
        }
        PermissionCard(
            title = "Usage access",
            desc = "Needed to read each app's cache size and to verify the clean. Open the list, pick Cache Cleaner and turn it on.",
            granted = usage,
            button = "Allow usage access",
            onClick = onUsage
        )

        Spacer(Modifier.height(20.dp))
        SoftButton(if (a11y && usage) "Continue" else "Skip for now", enabled = true, onClick = onContinue)
    }
}

@Composable
private fun PermissionCard(title: String, desc: String, granted: Boolean, button: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .soft()
            .padding(20.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
            Text(
                if (granted) "✓ Allowed" else "✗ Not allowed",
                color = if (granted) Good else Bad,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(desc, color = Muted, fontSize = 14.sp)
        if (!granted) {
            Spacer(Modifier.height(14.dp))
            SoftButton(button, enabled = true, onClick = onClick, compact = true)
        }
    }
}

// ---------- main ----------
@Composable
private fun MainScreen(
    phase: Phase,
    apps: List<AppItem>,
    loading: Boolean,
    freed: Long,
    remaining: Long,
    status: String,
    message: String?,
    tone: Tone,
    usage: Boolean,
    a11y: Boolean,
    onGithub: () -> Unit,
    onUsage: () -> Unit,
    onAccessibility: () -> Unit,
    onClean: () -> Unit,
    update: Updater.Info?,
    onUpdate: () -> Unit,
    onStop: () -> Unit
) {
    val total = remember(apps) { apps.sumOf { it.cacheBytes.coerceAtLeast(0L) } }
    val maxCache = remember(apps) { apps.maxOfOrNull { it.cacheBytes } ?: 0L }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item(key = "header", contentType = "header") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Logo(40.dp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Cache Cleaner",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "@ixrrohitt",
                    color = Accent2,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Accent2.copy(alpha = 0.10f))
                        .clickable { onGithub() }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                )
            }
        }
        if (update != null) {
            item(key = "update", contentType = "update") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp)
                        .soft()
                        .padding(16.dp)
                ) {
                    Text("Update available: ${update.tag}", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "A newer version is on GitHub. Download it and install over this one.",
                        color = Muted,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    SoftButton("Download update", enabled = true, onClick = onUpdate, compact = true)
                }
            }
        }
        item(key = "gauge", contentType = "gauge") {
            Spacer(Modifier.height(4.dp))
            Gauge(phase, total, freed, remaining, status, loading)
            Spacer(Modifier.height(28.dp))
            SoftButton(
                text = when (phase) {
                    Phase.Idle -> "Clean Now"
                    Phase.Cleaning -> "Stop"
                    Phase.Done -> "Clean Again"
                },
                enabled = true,
                onClick = if (phase == Phase.Cleaning) onStop else onClean
            )
            Spacer(Modifier.height(16.dp))
        }
        item(key = "message", contentType = "message") {
            AnimatedVisibility(visible = message != null) {
                MessageCard(message ?: "", tone)
            }
        }
        item(key = "status", contentType = "status") {
            StatusRow(usage, a11y, onUsage, onAccessibility)
        }
        if (!a11y) {
            item(key = "hint", contentType = "hint") {
                Text(
                    "Accessibility is kept OFF so payment apps (GPay, PhonePe, Paytm, banks) work normally. " +
                        "Tap Clean Now: it opens the setting, you turn Cache Cleaner on, come back, and cleaning starts. " +
                        "The service switches itself off when it is done.",
                    color = Muted,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp)
                )
            }
        }
        item(key = "apps-title", contentType = "title") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Apps", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
                Text(if (loading) "Scanning..." else "${apps.size} apps", color = Muted, fontSize = 14.sp)
            }
        }
        items(apps, key = { it.pkg }, contentType = { "app" }) { AppRow(it, maxCache) }
    }
}

@Composable
private fun StatusRow(
    usage: Boolean,
    a11y: Boolean,
    onUsage: () -> Unit,
    onAccessibility: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        StatusChip(
            modifier = Modifier.weight(1f),
            label = "Usage access",
            value = if (Build.VERSION.SDK_INT < 26) "Not needed" else if (usage) "Granted" else "Tap to allow",
            ok = usage,
            onClick = { if (!usage) onUsage() }
        )
        StatusChip(
            modifier = Modifier.weight(1f),
            label = "Accessibility",
            value = if (a11y) "On" else "Off (auto)",
            ok = a11y,
            onClick = { if (!a11y) onAccessibility() }
        )
    }
}

@Composable
private fun StatusChip(modifier: Modifier, label: String, value: String, ok: Boolean, onClick: () -> Unit) {
    Row(
        modifier
            .flat(16.dp)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (ok) Good else Bad)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(label, color = Muted, fontSize = 11.sp)
            Text(value, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
private fun MessageCard(text: String, tone: Tone) {
    Text(
        text,
        color = when (tone) {
            Tone.Good -> Good
            Tone.Warn -> Warn
            Tone.Bad -> Bad
        },
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .flat()
            .padding(16.dp)
    )
}

@Composable
private fun AppRow(item: AppItem, maxCache: Long) {
    val ctx = LocalContext.current
    val frac = if (item.cacheBytes <= 0 || maxCache <= 0) 0f
    else (item.cacheBytes.toFloat() / maxCache).coerceIn(0.03f, 1f)

    // Icons load lazily and are cached, so the list stays smooth.
    val icon by produceState<ImageBitmap?>(IconCache.peek(item.pkg), item.pkg) {
        if (value == null) value = withContext(Dispatchers.Default) { IconCache.load(ctx, item.pkg) }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 5.dp)
            .flat()
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val bmp = icon
        if (bmp != null) {
            Image(bmp, null, Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)))
        } else {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Track))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                item.label,
                color = Ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Track)
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(frac)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(Brush.horizontalGradient(listOf(Accent1, Accent2)))
                )
            }
        }
        Text(
            if (item.cacheBytes < 0) "—" else fmtSize(item.cacheBytes),
            color = Muted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

// ---------- gauge ----------
@Composable
private fun Gauge(
    phase: Phase,
    totalBytes: Long,
    freed: Long,
    remaining: Long,
    status: String,
    loading: Boolean
) {
    val clean = remaining <= CLEAN_LIMIT
    // Ring is a visual scale: 1 GB = full circle.
    val ringBytes = if (phase == Phase.Done) remaining else totalBytes
    val progress = animateFloatAsState(
        (ringBytes.toFloat() / 1.0e9f).coerceIn(0.03f, 1f),
        tween(1100, easing = FastOutSlowInEasing),
        label = "progress"
    )
    val shown = animateFloatAsState(
        if (phase == Phase.Done) freed.toFloat() else totalBytes.toFloat(),
        tween(900, easing = FastOutSlowInEasing),
        label = "shown"
    )

    // Animations run only while cleaning, so the idle screen draws no frames.
    val spin = remember { Animatable(0f) }
    val pulse = remember { Animatable(1f) }
    LaunchedEffect(phase) {
        if (phase == Phase.Cleaning) {
            launch {
                while (true) {
                    spin.snapTo(0f)
                    spin.animateTo(360f, tween(1100, easing = LinearEasing))
                }
            }
            launch {
                while (true) {
                    pulse.animateTo(1.04f, tween(450, easing = FastOutSlowInEasing))
                    pulse.animateTo(1f, tween(450, easing = FastOutSlowInEasing))
                }
            }
        } else {
            spin.snapTo(0f)
            pulse.snapTo(1f)
        }
    }

    Box(
        Modifier
            .size(260.dp)
            .graphicsLayer {
                val s = pulse.value
                scaleX = s
                scaleY = s
            }
            .soft(130.dp, 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize().padding(22.dp)) {
            val stroke = 20.dp.toPx()
            val topLeft = Offset(stroke / 2, stroke / 2)
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val style = Stroke(width = stroke, cap = StrokeCap.Round)

            drawArc(Track, 0f, 360f, false, topLeft, arcSize, style = style)

            if (phase == Phase.Cleaning) {
                rotate(spin.value) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0f to Accent1.copy(alpha = 0f),
                            0.75f to Accent2,
                            1f to Accent2
                        ),
                        startAngle = 0f,
                        sweepAngle = 270f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = style
                    )
                }
            } else {
                val brush = if (phase == Phase.Done) SolidColor(if (clean) Good else Warn)
                else Brush.sweepGradient(listOf(Accent1, Accent2, Accent1))
                rotate(-90f) {
                    drawArc(
                        brush = brush,
                        startAngle = 0f,
                        sweepAngle = 360f * progress.value,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = style
                    )
                }
            }
        }
        GaugeCenter(phase, shown, remaining, clean, status, loading)
    }
}

@Composable
private fun GaugeCenter(
    phase: Phase,
    shown: State<Float>,
    remaining: Long,
    clean: Boolean,
    status: String,
    loading: Boolean
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            when (phase) {
                Phase.Idle -> if (loading) "SCANNING..." else "CACHE FOUND"
                Phase.Cleaning -> "CLEANING..."
                Phase.Done -> "FREED"
            },
            color = Muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.5.sp
        )
        Spacer(Modifier.height(6.dp))
        Text(fmtSize(shown.value.toLong()), color = Ink, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        when (phase) {
            Phase.Cleaning -> Text(status, color = Muted, fontSize = 12.sp, maxLines = 1)
            Phase.Done -> if (clean)
                Text("✓ All clean", color = Good, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            else
                Text("${fmtSize(remaining)} left", color = Warn, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            else -> {}
        }
    }
}

// ---------- small pieces ----------
@Composable
private fun Logo(size: Dp) {
    Box(
        Modifier
            .size(size)
            .shadow(8.dp, CircleShape, ambientColor = Accent1.copy(alpha = 0.4f), spotColor = Accent2.copy(alpha = 0.5f))
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(Accent1, Accent2))),
        contentAlignment = Alignment.Center
    ) {
        Image(painterResource(R.drawable.ic_launcher_fg), null, Modifier.fillMaxSize())
    }
}

@Composable
private fun SoftButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) 0.95f else 1f, label = "btn")
    val shape = RoundedCornerShape(32.dp)

    Box(
        modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .shadow(
                if (enabled) 14.dp else 2.dp,
                shape,
                ambientColor = Accent1.copy(alpha = 0.4f),
                spotColor = Accent2.copy(alpha = 0.5f)
            )
            .clip(shape)
            .background(
                Brush.horizontalGradient(
                    if (enabled) listOf(Accent1, Accent2)
                    else listOf(Color(0xFFB8BED0), Color(0xFFB8BED0))
                )
            )
            .clickable(interactionSource = src, indication = null, enabled = enabled, onClick = onClick)
            .padding(
                horizontal = if (compact) 24.dp else 44.dp,
                vertical = if (compact) 12.dp else 16.dp
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = Color.White,
            fontSize = if (compact) 15.sp else 18.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
