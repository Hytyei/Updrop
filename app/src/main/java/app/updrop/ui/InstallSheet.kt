package app.updrop.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import app.updrop.data.Recommender
import app.updrop.install.InstallAccess
import app.updrop.install.InstallState
import app.updrop.install.Installer
import app.updrop.install.LineState
import app.updrop.install.LogLine
import app.updrop.install.Phase
import kotlinx.coroutines.flow.first

/** The built-in installer's screen: progress ring, plain-language log, and clear help when it fails. */
@Composable
fun InstallScreen(vm: MainViewModel, s: InstallState) {
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val owner = LocalLifecycleOwner.current
    val apps by vm.apps.collectAsState()

    fun close() { Installer.dismiss(ctx); vm.refreshInstalled() }

    // open Android's own confirmation once per prompt, only while we are actually on screen
    LaunchedEffect(s.confirmSerial) {
        val confirm = s.confirm ?: return@LaunchedEffect
        owner.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        if (Installer.claimPrompt(s.confirmSerial)) launchPrompt(ctx, confirm)
    }
    // once we are back in front after the prompt, give Android a moment to answer, then show it as installing
    val lifecycleState by owner.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(s.phase, s.confirmSerial, lifecycleState) {
        if (s.phase == Phase.CONFIRM && lifecycleState == Lifecycle.State.RESUMED) {
            kotlinx.coroutines.delay(2500)
            Installer.promptClosed(s.confirmSerial)
        }
    }
    // never leave the user stuck if Android stays silent
    var slow by remember(s.run, s.phase) { mutableStateOf(false) }
    LaunchedEffect(s.run, s.phase) { if (s.phase == Phase.INSTALLING) { kotlinx.coroutines.delay(15_000); slow = true } }
    BackHandler { if (s.finished || s.phase == Phase.CONFLICT || s.phase == Phase.NEEDS_PERMISSION || slow) close() }
    // remember the signing key of the flavour that was just read
    LaunchedEffect(s.plan?.signer) {
        val key = s.plan?.signer ?: return@LaunchedEffect
        if (s.pageUrl != null && s.flavour != null) vm.learnSigner(s.pageUrl, s.flavour, key)
    }
    LaunchedEffect(s.phase) {
        if (s.phase == Phase.DONE || s.phase == Phase.FAILED) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        if (s.phase == Phase.DONE) vm.refreshInstalled()
    }

    Box(
        Modifier.fillMaxSize().background(C.Black).pointerInput(Unit) { detectNothing() },
    ) {
        SparkField(count = 14, intensity = if (s.finished) 0.5f else 1.1f)
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 22.dp)) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(24.dp))
                Text(
                    s.plan?.label ?: s.fileName, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                )
                s.plan?.let {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(it.format, C.Glow); Chip(it.versionName); Chip(Installer.size(it.apkBytes + it.obbBytes))
                    }
                }
                Spacer(Modifier.height(26.dp))
                ProgressRing(s)
                Spacer(Modifier.height(20.dp))
                AnimatedContent(
                    targetState = headline(s),
                    transitionSpec = {
                        (fadeIn(tween(Motion.BASE, easing = Motion.EaseOut)) + slideInVertically(tween(Motion.BASE, easing = Motion.EaseOut)) { it / 4 })
                            .togetherWith(fadeOut(tween(100)))
                    },
                    label = "headline",
                ) { h -> Text(h, color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }
                Text(subline(s), color = C.Dim, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))

                s.conflict?.takeIf { s.phase == Phase.CONFLICT }?.let { c ->
                    val app = apps.firstOrNull { it.pageUrl == s.pageUrl }
                    val installed by vm.installed.collectAsState()
                    val match = app?.let { a -> a.variants.firstOrNull { Recommender.signatureMatch(a, it, installed[a.pageUrl]) == true } }
                    Panel(C.Warn) {
                        Text(c.reason, color = C.Text, fontSize = 14.sp)
                        if (match != null) Text("“${match.labelIn(app.name)}” on this page is signed like your installed copy. Installing that one keeps your data.", color = C.Glow, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                        Text("Uninstalling first erases the app's saves, logins and settings. Without root they can't be copied out, so use the app's own backup or account sync before you continue.", color = C.Warn, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                    }
                }
                s.warning?.let { w -> Panel(C.Warn) { Text(w, color = C.Text, fontSize = 13.sp) } }
                s.problem?.takeIf { s.phase == Phase.FAILED }?.let { p ->
                    Panel(C.Bad, shake = true) {
                        Text(p.explanation, color = C.Text, fontSize = 14.sp)
                        if (p.tips.isNotEmpty()) Text("Try this", color = C.Dim, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                        p.tips.forEach { tip ->
                            Row(Modifier.padding(top = 6.dp)) {
                                Box(Modifier.padding(top = 6.dp).size(5.dp).background(C.Glow, CircleShape))
                                Spacer(Modifier.width(9.dp))
                                Text(tip, color = C.Text.copy(alpha = 0.9f), fontSize = 13.sp)
                            }
                        }
                        p.raw?.takeIf { it.isNotBlank() }?.let { raw ->
                            Text(raw.take(240), color = C.Dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 12.dp))
                        }
                        Row(
                            Modifier.padding(top = 8.dp).clickable { copyDetails(ctx, s) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, tint = C.Dim, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(7.dp))
                            Text("Copy details", color = C.Dim, fontSize = 13.sp)
                        }
                    }
                }
                LogPanel(s.log)
                Spacer(Modifier.height(16.dp))
            }
            Actions(vm, s, slow, ::close)
        }
    }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectNothing() {
    // swallow touches so nothing behind this screen reacts
    awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
}

private fun headline(s: InstallState) = when (s.phase) {
    Phase.READING -> "Checking the package"
    Phase.NEEDS_PERMISSION -> "One permission needed"
    Phase.CONFLICT -> "Can't update in place"
    Phase.COPYING -> "Preparing"
    Phase.CONFIRM -> "Confirm on the prompt"
    Phase.INSTALLING -> if (s.uninstalling) "Uninstalling" else "Installing"
    Phase.DATA -> "Copying game data"
    Phase.DONE -> if (s.warning == null) "Installed" else "Installed, one step left"
    Phase.FAILED -> s.problem?.title ?: "Install failed"
}

private fun subline(s: InstallState) = when (s.phase) {
    Phase.READING -> s.detail.ifBlank { "Making sure it fits this phone" }
    Phase.NEEDS_PERMISSION -> "Android asks you to allow Updrop to install apps. You only do this once."
    Phase.CONFLICT -> "Android would refuse this file over your installed copy"
    Phase.COPYING, Phase.DATA -> s.detail.ifBlank { "Starting" }
    Phase.CONFIRM -> "Android shows its own confirmation. Nothing happens until you approve it."
    Phase.INSTALLING -> "This can take a minute for big apps"
    Phase.DONE -> s.plan?.let { "Version ${it.versionName} is on your phone" } ?: ""
    Phase.FAILED -> "Nothing was changed on your phone"
}

@Composable
private fun ProgressRing(s: InstallState) {
    val still = reducedMotion()
    val inf = rememberInfiniteTransition(label = "ring")
    val spin by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "spin")
    val busy = s.phase == Phase.READING || s.phase == Phase.INSTALLING || s.phase == Phase.COPYING || s.phase == Phase.DATA
    val target = when (s.phase) { Phase.DONE, Phase.FAILED -> 1f; else -> s.progress ?: 0f }
    val shown by animateFloatAsState(target, tween(Motion.BASE, easing = LinearEasing), label = "p")
    val color = when (s.phase) { Phase.FAILED -> C.Bad; Phase.CONFLICT, Phase.NEEDS_PERMISSION -> C.Warn; else -> C.Glow }
    var burst = if (s.phase == Phase.DONE) 1 else 0
    Box(Modifier.size(168.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(152.dp).glow(color, if (s.finished) 0.3f else 0.18f, 1.25f)) {
            val w = 7.dp.toPx()
            val tl = Offset(w / 2, w / 2)
            val sz = Size(size.width - w, size.height - w)
            drawArc(C.Stroke, 0f, 360f, false, tl, sz, style = Stroke(w))
            if (busy && s.progress == null) {
                rotate(if (still) 0f else spin) {
                    drawArc(Brush.sweepGradient(listOf(Color.Transparent, C.Green, C.Lime)), 0f, 300f, false, tl, sz, style = Stroke(w, cap = StrokeCap.Round))
                }
            } else {
                val sweep = if (s.phase == Phase.CONFLICT || s.phase == Phase.NEEDS_PERMISSION || s.phase == Phase.CONFIRM) 360f else shown * 360f
                drawArc(if (s.phase == Phase.CONFIRM) C.Green else color, -90f, sweep, false, tl, sz, style = Stroke(w, cap = StrokeCap.Round))
            }
        }
        AnimatedContent(
            targetState = when {
                s.phase == Phase.DONE -> "ok"
                s.phase == Phase.FAILED -> "bad"
                s.phase == Phase.CONFLICT || s.phase == Phase.NEEDS_PERMISSION -> "warn"
                s.phase == Phase.CONFIRM -> "ask"
                s.progress != null -> "pct"
                else -> "wait"
            },
            transitionSpec = { fadeIn(tween(Motion.BASE, easing = Motion.EaseOut)).togetherWith(fadeOut(tween(100))) },
            label = "center",
        ) { k ->
            when (k) {
                "ok" -> Icon(Icons.Rounded.Check, "Done", tint = C.Lime, modifier = Modifier.size(62.dp))
                "bad" -> Icon(Icons.Rounded.PriorityHigh, "Failed", tint = C.Bad, modifier = Modifier.size(58.dp))
                "warn" -> Icon(Icons.Rounded.WarningAmber, null, tint = C.Warn, modifier = Modifier.size(54.dp))
                "ask" -> Text("?", color = C.Glow, fontSize = 48.sp, fontWeight = FontWeight.Black)
                "pct" -> Text("${((s.progress ?: 0f) * 100).toInt()}%", color = C.Text, fontSize = 34.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                else -> Text("···", color = C.Glow, fontSize = 30.sp, fontWeight = FontWeight.Black)
            }
        }
        if (burst > 0) {
            val trigger = remember { androidx.compose.runtime.mutableIntStateOf(0) }
            LaunchedEffect(Unit) { trigger.intValue = 1 }
            Burst(trigger.intValue, Modifier.size(168.dp))
        }
    }
}

@Composable
private fun Panel(color: Color, shake: Boolean = false, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val x = remember { Animatable(0f) }
    val still = reducedMotion()
    LaunchedEffect(Unit) {
        if (shake && !still) x.animateTo(0f, keyframes { durationMillis = 260; -5f at 50; 5f at 110; -3f at 170; 2f at 215 })
    }
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.padding(top = 18.dp).fillMaxWidth().enter(1).graphicsLayer { translationX = x.value.dp.toPx() }.clip(shape)
            .background(color.copy(alpha = 0.08f)).border(1.dp, color.copy(alpha = 0.45f), shape).padding(15.dp),
        content = content,
    )
}

@Composable
private fun LogPanel(log: List<LogLine>) {
    if (log.isEmpty()) return
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.padding(top = 18.dp).fillMaxWidth().clip(shape).background(C.Card).border(1.dp, C.Stroke, shape)
            .animateContentSize(tween(Motion.BASE, easing = Motion.EaseOut)).padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        log.takeLast(9).forEach { l ->
            androidx.compose.runtime.key(l.text) {
                Row(Modifier.padding(vertical = 4.dp).enter(0), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                        when (l.state) {
                            LineState.ACTIVE -> PulseDot(C.Glow, size = 5.dp)
                            LineState.OK -> Icon(Icons.Rounded.Check, null, tint = C.Glow, modifier = Modifier.size(14.dp))
                            LineState.WARN -> Icon(Icons.Rounded.WarningAmber, null, tint = C.Warn, modifier = Modifier.size(14.dp))
                            LineState.ERROR -> Icon(Icons.Rounded.Close, null, tint = C.Bad, modifier = Modifier.size(14.dp))
                        }
                    }
                    Spacer(Modifier.width(9.dp))
                    Text(l.text, color = if (l.state == LineState.ACTIVE) C.Text else C.Dim, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun Actions(vm: MainViewModel, s: InstallState, slow: Boolean, close: () -> Unit) {
    val ctx = LocalContext.current
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Installer.onResume(ctx) }
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (s.phase) {
            Phase.NEEDS_PERMISSION -> {
                BigButton("Allow installs", true) {
                    if (InstallAccess.needsInstallPermission(ctx)) ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")))
                    else if (Build.VERSION.SDK_INT < 30) storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                BigButton("Cancel", false, onClick = close)
            }
            Phase.CONFLICT -> {
                BigButton("Cancel", true, onClick = close)
                BigButton("Uninstall old copy and install", false, tint = C.Bad) { Installer.uninstallAndInstall(ctx) }
            }
            Phase.CONFIRM -> {
                BigButton("Show the prompt again", true) { s.confirm?.let { launchPrompt(ctx, it) } }
                BigButton("Cancel", false, onClick = close)
            }
            Phase.DONE -> {
                val launch = s.plan?.let { ctx.packageManager.getLaunchIntentForPackage(it.packageName) }
                if (launch != null) BigButton("Open ${s.plan.label}", true) { close(); runCatching { ctx.startActivity(launch) } }
                BigButton("Done", launch == null, onClick = close)
            }
            Phase.FAILED -> {
                BigButton("Retry", true) { Installer.retry(ctx) }
                BigButton("Close", false, onClick = close)
            }
            Phase.READING, Phase.COPYING, Phase.DATA -> BigButton("Cancel", false, onClick = close)
            Phase.INSTALLING -> {
                Text(if (slow) "Taking longer than usual." else "Android is working. Keep your phone on.", color = C.Faint, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(8.dp))
                if (slow) {
                    s.confirm?.let { prompt -> BigButton("Show Android's prompt again", true) { launchPrompt(ctx, prompt) } }
                    BigButton(if (s.plan?.obbs?.isNotEmpty() == true) "Close (game data won't be copied)" else "Close", false, onClick = close)
                }
            }
        }
    }
}

@Composable
fun BigButton(label: String, primary: Boolean, tint: Color = C.Text, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier.fillMaxWidth().pressScale(src).height(52.dp).clip(shape)
            .background(if (primary) Brush.horizontalGradient(listOf(C.Green, Color(0xFF1A9A1A))) else Brush.horizontalGradient(listOf(C.CardHi, C.CardHi)))
            .border(1.dp, if (primary) C.Glow.copy(alpha = 0.5f) else C.Stroke, shape)
            .clickable(src, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (primary) Color.White else tint, fontWeight = FontWeight.Bold, fontSize = 15.sp) }
}

private fun launchPrompt(ctx: Context, confirm: Intent) {
    runCatching { ctx.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(ctx, "Couldn't open Android's prompt: ${it.message}", Toast.LENGTH_LONG).show() }
}

private fun copyDetails(ctx: Context, s: InstallState) {
    val text = buildString {
        appendLine("Updrop install report")
        appendLine("File: ${s.fileName}")
        s.plan?.let { appendLine("Package: ${it.packageName} ${it.versionName} (${it.versionCode}), ${it.format}") }
        appendLine("Phone: ${app.updrop.data.DeviceInfo.model}, ${app.updrop.data.DeviceInfo.android}, ${app.updrop.data.DeviceInfo.supportedAbis.joinToString()}")
        s.problem?.let { appendLine("Problem: ${it.title}"); it.raw?.let { r -> appendLine("Android: $r") } }
        s.log.forEach { appendLine("- [${it.state}] ${it.text}") }
    }
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("install report", text))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
}
