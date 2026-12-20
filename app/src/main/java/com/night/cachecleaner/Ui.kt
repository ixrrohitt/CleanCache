package com.night.cachecleaner

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
private val Bad = Color(0xFFE5566D)

enum class Phase { Idle, Cleaning, Done }

fun fmtSize(bytes: Long): String {
    val v = if (bytes < 0) 0L else bytes
    return when {
        v >= (1L shl 30) -> String.format(Locale.US, "%.2f GB", v / 1073741824.0)
        v >= (1L shl 20) -> String.format(Locale.US, "%.1f MB", v / 1048576.0)
        v >= 1024 -> String.format(Locale.US, "%d KB", v / 1024)
        else -> "0 KB"
    }
}

private fun Modifier.soft(radius: Dp = 24.dp, elevation: Dp = 12.dp, fill: Color = Surface): Modifier {
    val shape = RoundedCornerShape(radius)
    return this
        .shadow(elevation, shape, ambientColor = Color(0xFF9FAAC2), spotColor = Color(0xFF8F9BB5))
        .clip(shape)
        .background(fill)
        .border(1.dp, Brush.linearGradient(listOf(Color.White, Color(0x22FFFFFF))), shape)
}

// ---------- root ----------
@Composable
fun App(tick: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val usage = remember(tick) { Cleaner.hasUsageAccess(ctx) }
    val shizuku = remember(tick) { Cleaner.shizukuState() }

    var skipped by rememberSaveable { mutableStateOf(false) }
    var apps by remember { mutableStateOf(emptyList<AppItem>()) }
    var loading by remember { mutableStateOf(true) }
    var phase by remember { mutableStateOf(Phase.Idle) }
    var freed by remember { mutableLongStateOf(0L) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageOk by remember { mutableStateOf(true) }

    LaunchedEffect(tick, usage) {
        loading = true
        apps = loadApps(ctx, usage)
        loading = false
    }

    val needOnboarding = Build.VERSION.SDK_INT >= 26 && !usage && !skipped

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(BgTop, Bg)))
            .systemBarsPadding()
    ) {
        if (needOnboarding) {
            PermissionScreen(
                usage = usage,
                shizuku = shizuku,
                onUsage = { Cleaner.openUsageSettings(ctx) },
                onShizuku = {
                    when (shizuku) {
                        Cleaner.ShizukuState.NoPermission -> Cleaner.requestShizuku()
                        else -> Cleaner.openShizukuSite(ctx)
                    }
                },
                onContinue = { skipped = true }
            )
        } else {
            MainScreen(
                phase = phase,
                apps = apps,
                loading = loading,
                freed = freed,
                message = message,
                messageOk = messageOk,
                usage = usage,
                onUsage = { Cleaner.openUsageSettings(ctx) },
                onClean = {
                    if (phase != Phase.Cleaning) {
                        phase = Phase.Cleaning
                        message = null
                        scope.launch {
                            val t0 = System.currentTimeMillis()
                            val cacheBefore = apps.sumOf { it.cacheBytes.coerceAtLeast(0L) }
                            val r = Cleaner.clean(ctx)
                            val fresh = loadApps(ctx, usage)
                            val cacheAfter = fresh.sumOf { it.cacheBytes.coerceAtLeast(0L) }
                            val elapsed = System.currentTimeMillis() - t0
                            if (elapsed < 1500) delay(1500 - elapsed)
                            apps = fresh
                            if (r.ok) {
                                freed = maxOf(r.freedBytes, cacheBefore - cacheAfter).coerceAtLeast(0L)
                                message = "Cleaned using ${r.method} method"
                                messageOk = true
                                phase = Phase.Done
                            } else {
                                message = r.message
                                messageOk = false
                                phase = Phase.Idle
                            }
                        }
                    }
                }
            )
        }
    }
}

// ---------- onboarding ----------
@Composable
private fun PermissionScreen(
    usage: Boolean,
    shizuku: Cleaner.ShizukuState,
    onUsage: () -> Unit,
    onShizuku: () -> Unit,
    onContinue: () -> Unit
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Logo(96.dp)
        Spacer(Modifier.height(20.dp))
        Text("Welcome", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Ink)
        Spacer(Modifier.height(6.dp))
        Text(
            "Allow these once and cleaning will just work.",
            color = Muted,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp)
        )
        Spacer(Modifier.height(24.dp))

        PermissionCard(
            title = "Usage access",
            desc = "Needed to read each app's cache size. Open the list, pick Cache Cleaner and turn it on.",
            granted = usage,
            button = "Allow usage access",
            onClick = onUsage
        )
        PermissionCard(
            title = "Shizuku (optional)",
            desc = when (shizuku) {
                Cleaner.ShizukuState.Ready -> "Connected. Deepest clean is enabled."
                Cleaner.ShizukuState.NoPermission -> "Shizuku is running. Allow Cache Cleaner to use it."
                Cleaner.ShizukuState.NotRunning -> "Install and start Shizuku for the most complete cleaning."
            },
            granted = shizuku == Cleaner.ShizukuState.Ready,
            button = if (shizuku == Cleaner.ShizukuState.NoPermission) "Allow Shizuku" else "Get Shizuku",
            onClick = onShizuku
        )

        Spacer(Modifier.height(20.dp))
        SoftButton(if (usage) "Continue" else "Skip for now", enabled = true, onClick = onContinue)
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
            if (granted) Text("✓ Allowed", color = Good, fontWeight = FontWeight.SemiBold)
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
    message: String?,
    messageOk: Boolean,
    usage: Boolean,
    onUsage: () -> Unit,
    onClean: () -> Unit
) {
    val total = apps.sumOf { it.cacheBytes.coerceAtLeast(0L) }
    val maxCache = apps.maxOfOrNull { it.cacheBytes } ?: 0L

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Logo(40.dp)
                Spacer(Modifier.width(12.dp))
                Text("Cache Cleaner", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
            }
        }
        item {
            Spacer(Modifier.height(12.dp))
            Gauge(phase, total, freed)
            Spacer(Modifier.height(28.dp))
            SoftButton(
                text = when (phase) {
                    Phase.Idle -> "Clean Now"
                    Phase.Cleaning -> "Cleaning..."
                    Phase.Done -> "Clean Again"
                },
                enabled = phase != Phase.Cleaning,
                onClick = onClean
            )
            Spacer(Modifier.height(16.dp))
        }
        item {
            AnimatedVisibility(visible = message != null) {
                MessageCard(message ?: "", messageOk)
            }
        }
        if (!usage && Build.VERSION.SDK_INT >= 26) {
            item {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp)
                        .soft(20.dp, 6.dp)
                        .clickable { onUsage() }
                        .padding(16.dp)
                ) {
                    Text("Allow usage access", fontWeight = FontWeight.Bold, color = Accent2)
                    Text("Tap to see each app's cache size.", color = Muted, fontSize = 13.sp)
                }
            }
        }
        item {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Apps", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
                Text(
                    if (loading) "Scanning..." else "${apps.size} apps",
                    color = Muted,
                    fontSize = 14.sp
                )
            }
        }
        items(apps, key = { it.pkg }) { AppRow(it, maxCache) }
    }
}

@Composable
private fun MessageCard(text: String, ok: Boolean) {
    Text(
        text,
        color = if (ok) Good else Bad,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .soft(20.dp, 6.dp)
            .padding(16.dp)
    )
}

@Composable
private fun AppRow(item: AppItem, maxCache: Long) {
    val target = if (item.cacheBytes <= 0 || maxCache <= 0) 0f
    else (item.cacheBytes.toFloat() / maxCache).coerceIn(0.03f, 1f)
    val frac by animateFloatAsState(target, tween(800, easing = FastOutSlowInEasing), label = "bar")

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .soft(20.dp, 6.dp)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val icon = item.icon
        if (icon != null) {
            Image(icon, null, Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)))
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
private fun Gauge(phase: Phase, totalBytes: Long, freed: Long) {
    // Arc is a visual scale: 1 GB of cache = full ring.
    val target = if (phase == Phase.Done) 0.03f
    else (totalBytes.toFloat() / 1.0e9f).coerceIn(0.04f, 1f)
    val progress by animateFloatAsState(target, tween(1100, easing = FastOutSlowInEasing), label = "progress")
    val shown by animateFloatAsState(
        if (phase == Phase.Done) freed.toFloat() else totalBytes.toFloat(),
        tween(900, easing = FastOutSlowInEasing),
        label = "shown"
    )

    val inf = rememberInfiniteTransition(label = "inf")
    val spin by inf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "spin"
    )
    val pulse by inf.animateFloat(
        initialValue = 1f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse"
    )
    val scale = if (phase == Phase.Cleaning) pulse else 1f

    Box(
        Modifier
            .size(260.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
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
                rotate(spin) {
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
                val brush = if (phase == Phase.Done) SolidColor(Good)
                else Brush.sweepGradient(listOf(Accent1, Accent2, Accent1))
                rotate(-90f) {
                    drawArc(
                        brush = brush,
                        startAngle = 0f,
                        sweepAngle = 360f * progress,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = style
                    )
                }
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                when (phase) {
                    Phase.Idle -> "CACHE FOUND"
                    Phase.Cleaning -> "CLEANING..."
                    Phase.Done -> "FREED"
                },
                color = Muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(fmtSize(shown.toLong()), color = Ink, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            if (phase == Phase.Done) {
                Spacer(Modifier.height(4.dp))
                Text("✓ All clean", color = Good, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ---------- small pieces ----------
@Composable
private fun Logo(size: Dp) {
    Box(
        Modifier
            .size(size)
            .shadow(10.dp, CircleShape, ambientColor = Accent1.copy(alpha = 0.4f), spotColor = Accent2.copy(alpha = 0.5f))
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
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, label = "btn")
    val shape = RoundedCornerShape(32.dp)

    Box(
        modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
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
