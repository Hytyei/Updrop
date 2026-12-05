package app.updrop.install

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import app.updrop.data.DeviceInfo
import app.updrop.data.Installed
import app.updrop.data.Signer
import app.updrop.work.Notifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipFile

enum class Phase { READING, NEEDS_PERMISSION, CONFLICT, COPYING, CONFIRM, INSTALLING, DATA, DONE, FAILED }

enum class LineState { ACTIVE, OK, WARN, ERROR }

data class LogLine(val text: String, val state: LineState)

/** Why Android would refuse this file over the installed copy. */
data class Conflict(val reason: String, val installedVersion: String)

data class InstallState(
    val run: Long,
    val fileName: String,
    val pageUrl: String? = null,
    val flavour: String? = null,            // watched-page flavour, to remember its signing key
    val plan: PackagePlan? = null,
    val phase: Phase = Phase.READING,
    val progress: Float? = null,            // null = unknown
    val detail: String = "",                // "120 MB of 640 MB"
    val log: List<LogLine> = emptyList(),
    val problem: InstallProblem? = null,
    val conflict: Conflict? = null,
    val confirm: Intent? = null,            // Android's own "Install?" / "Uninstall?" screen
    val confirmSerial: Int = 0,             // bumps for every new prompt so the UI opens it once
    val uninstalling: Boolean = false,
    val warning: String? = null,            // shown on the success screen (e.g. game data needs a manual step)
) {
    val finished get() = phase == Phase.DONE || phase == Phase.FAILED
}

/** Where the package comes from: a file we can read, or a content:// URI from another app. */
sealed interface Source {
    data class Path(val file: File) : Source
    data class Content(val uri: Uri) : Source
}

/**
 * The built-in installer. Lives outside any screen so an install survives navigation;
 * one install at a time, driven by Android's PackageInstaller sessions.
 */
object Installer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<InstallState?>(null)
    val state = _state.asStateFlow()

    /** True while Updrop's UI is on screen; otherwise prompts become notifications. */
    @Volatile var uiVisible = false

    private var job: Job? = null
    private var sessionId = -1
    private var source: Source? = null
    private var local: File? = null          // readable file for the current run
    private var counter = 0L
    private var promptShown = 0

    /** True once per new Android prompt, so a recreated screen doesn't open it twice. */
    fun claimPrompt(serial: Int): Boolean = (serial != promptShown).also { promptShown = serial }

    private const val BIG = 150L * 1024 * 1024
    const val ACTION_STATUS = "app.updrop.INSTALL_STATUS"

    // ───────────────────────────── entry points ─────────────────────────────

    /** False when another install is still running (its screen is already showing). */
    fun install(context: Context, src: Source, fileName: String? = null, pageUrl: String? = null, flavour: String? = null): Boolean {
        val c = context.applicationContext
        val current = _state.value
        if (current != null && !current.finished) return false
        val run = System.currentTimeMillis() + (counter++)
        source = src
        local = null
        promptShown = 0
        _state.value = InstallState(run, fileName ?: nameOf(c, src), pageUrl, flavour)
        // read an external URI now: the permission to read it ends with the activity that received it
        job = scope.launch { prepare(c, run) }
        return true
    }

    fun retry(context: Context) {
        val s = _state.value ?: return
        // reuse the imported copy: the original app's read permission may be gone by now
        val src = local?.takeIf { it.canRead() }?.let { Source.Path(it) } ?: source ?: return
        job?.cancel()
        abandon(context)
        _state.value = null
        install(context, src, s.fileName, s.pageUrl, s.flavour)
    }

    /** Cancels whatever is running and closes the sheet. */
    fun dismiss(context: Context) {
        prefs(context).edit().clear().apply()
        job?.cancel()
        abandon(context)
        _state.value = null
        InstallService.stop(context)
        cleanCache(context)
    }

    /** Called on app start: drops sessions left over from a killed process. */
    fun cleanup(context: Context) {
        if (_state.value != null) return
        val pi = context.packageManager.packageInstaller
        runCatching { pi.mySessions.forEach { runCatching { pi.abandonSession(it.sessionId) } } }
        // Android may restart Updrop while the user is allowing installs in Settings: pick that install up again
        val saved = prefs(context)
        val path = saved.getString("path", null)
        val recent = System.currentTimeMillis() - saved.getLong("at", 0) < 10 * 60_000
        val name = saved.getString("name", null)
        val page = saved.getString("page", null)
        val flavour = saved.getString("flavour", null)
        saved.edit().clear().apply()
        if (path != null && recent && File(path).canRead()) install(context, Source.Path(File(path)), name, page, flavour)
        else cleanCache(context)
    }

    private fun prefs(c: Context) = c.getSharedPreferences("updrop-install", Context.MODE_PRIVATE)

    /** Back from the "allow installs" settings page. */
    fun onResume(context: Context) {
        val s = _state.value ?: return
        if (s.phase == Phase.NEEDS_PERMISSION && !InstallAccess.needsInstallPermission(context) && !InstallAccess.needsStorage(context, s.plan)) {
            val run = s.run
            set(run) { it.copy(phase = Phase.READING) }
            job = scope.launch { preflight(context.applicationContext, run) }
        }
    }

    /** The user accepted losing the old app's data. */
    fun uninstallAndInstall(context: Context) {
        val c = context.applicationContext
        val s = _state.value ?: return
        val pkg = s.plan?.packageName ?: return
        if (s.phase != Phase.CONFLICT || pkg == c.packageName) return
        set(s.run) { it.copy(phase = Phase.INSTALLING, uninstalling = true, progress = null, log = it.log.settle() + LogLine("Removing the old copy", LineState.ACTIVE)) }
        runCatching { c.packageManager.packageInstaller.uninstall(pkg, statusIntent(c, s.run, "uninstall").intentSender) }
            .onFailure { fail(c, s.run, InstallProblem("Couldn't uninstall", "Android refused to open the uninstall prompt.", listOf("Uninstall the app from Settings, then tap Retry."), it.message)) }
    }

    // ───────────────────────────── pipeline ─────────────────────────────

    private suspend fun prepare(c: Context, run: Long) = guard(c, run) {
        line(run, "Opening ${_state.value?.fileName}")
        val file = resolve(c, run)
        local = file
        line(run, "Reading the package")
        val plan = PackageReader.read(c, file, _state.value?.fileName ?: file.name)
        set(run) { it.copy(plan = plan) }
        line(run, "${plan.label} ${plan.versionName} · ${plan.format} · ${size(plan.apkBytes + plan.obbBytes)}", LineState.OK)
        plan.notes.forEach { line(run, it, LineState.OK) }
        if (plan.obbs.isNotEmpty()) line(run, "Game data: ${plan.obbs.size} OBB file${if (plan.obbs.size > 1) "s" else ""} (${size(plan.obbBytes)})", LineState.OK)
        preflight(c, run)
    }

    private suspend fun preflight(c: Context, run: Long) = guard(c, run) {
        val plan = _state.value?.plan ?: return@guard
        val file = local ?: return@guard
        line(run, "Checking this phone")

        if (plan.minSdk > Build.VERSION.SDK_INT) throw InstallProblem(
            "Needs a newer Android", "${plan.label} requires Android API ${plan.minSdk}; this phone is API ${Build.VERSION.SDK_INT}.",
            listOf("Look for an older version on the Farsroid page."),
        )
        val floor = if (Build.VERSION.SDK_INT >= 35) 24 else if (Build.VERSION.SDK_INT >= 34) 23 else 0
        if (plan.targetSdk < floor) throw InstallProblem(
            "Made for a very old Android", "Android ${Build.VERSION.RELEASE} blocks apps built for API ${plan.targetSdk} for security reasons.",
            listOf("Look for a newer version of the app."),
        )
        if (plan.format == "APK") {
            val abis = nativeAbis(file)
            if (abis.isNotEmpty() && abis.none { it in DeviceInfo.supportedAbis }) throw InstallProblem(
                "Built for a different processor", "This APK has code for ${abis.joinToString()}; this phone runs ${DeviceInfo.supportedAbis.joinToString()}.",
                listOf("Download the file marked for your CPU (usually ARM64)."),
            )
        }

        val storage = c.getSystemService(StorageManager::class.java)
        val free = runCatching { storage.getAllocatableBytes(StorageManager.UUID_DEFAULT) }.getOrDefault(Long.MAX_VALUE)
        val need = plan.apkBytes * 16 / 10 + plan.obbBytes   // staged copy plus what Android unpacks
        if (free < need) throw InstallProblem(
            "Not enough storage", "Installing needs about ${size(need)} free; only ${size(free)} is available.",
            listOf("Delete large files or unused apps, then tap Retry."),
        )

        val installed: Installed? = DeviceInfo.installed(c, plan.packageName)
        if (installed != null) {
            val conflict = when {
                plan.signer != null && installed.signer != null && plan.signer != installed.signer -> Conflict(
                    "This file is signed with a different key (${Signer.short(plan.signer)}) than the ${plan.label} on your phone (${Signer.short(installed.signer)}).",
                    installed.versionName,
                )
                plan.versionCode < installed.versionCode -> Conflict("This file (${plan.versionName}) is older than the installed ${installed.versionName}.", installed.versionName)
                else -> null
            }
            if (conflict != null && plan.packageName == c.packageName) throw InstallProblem(
                "This Updrop file can't replace yours", conflict.reason + " Updrop won't uninstall itself.",
                listOf("Only install Updrop from its official GitHub releases."),
            )
            if (conflict != null) {
                line(run, "Can't update the installed copy in place", LineState.WARN)
                set(run) { it.copy(phase = Phase.CONFLICT, conflict = conflict, log = it.log.settle()) }
                InstallService.stop(c)
                return@guard
            }
            line(run, "Updates ${installed.versionName} in place; app data is kept", LineState.OK)
        }

        if (InstallAccess.needsInstallPermission(c) || InstallAccess.needsStorage(c, plan)) {
            line(run, "Waiting for permission", LineState.WARN)
            prefs(c).edit().putString("path", file.absolutePath).putString("name", _state.value?.fileName)
                .putString("page", _state.value?.pageUrl).putString("flavour", _state.value?.flavour)
                .putLong("at", System.currentTimeMillis()).apply()
            set(run) { it.copy(phase = Phase.NEEDS_PERMISSION, log = it.log.settle()) }
            InstallService.stop(c)
            return@guard
        }
        copyAndCommit(c, run)
    }

    private suspend fun copyAndCommit(c: Context, run: Long) = guard(c, run) {
        val plan = _state.value?.plan ?: return@guard
        val file = local ?: return@guard
        prefs(c).edit().clear().apply()
        if (plan.apkBytes + plan.obbBytes > BIG) InstallService.start(c, plan.label)
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(plan.packageName)
            setSize(plan.apkBytes)
            if (Build.VERSION.SDK_INT >= 26) setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        set(run) { it.copy(phase = Phase.COPYING, progress = 0f, uninstalling = false) }
        line(run, "Preparing ${plan.parts.size} package${if (plan.parts.size > 1) "s" else ""}")
        val id = installer.createSession(params)
        sessionId = id
        installer.openSession(id).use { session ->
            val total = plan.apkBytes.coerceAtLeast(1)
            var done = 0L
            val zip = if (plan.parts.any { it.entry != null }) ZipFile(file) else null
            zip.use { z ->
                plan.parts.forEachIndexed { i, part ->
                    val input: InputStream = if (part.entry == null) file.inputStream() else z!!.getInputStream(z.getEntry(part.entry))
                    input.use { src ->
                        session.openWrite("$i.apk", 0, part.size).use { out ->
                            done = pump(run, src, out, done, total)
                            session.fsync(out)
                        }
                    }
                    session.setStagingProgress(done.toFloat() / total)
                }
            }
            line(run, "Packages ready", LineState.OK)
            line(run, "Handing over to Android")
            set(run) { it.copy(phase = Phase.INSTALLING, progress = null, detail = "") }
            session.commit(statusIntent(c, run, "install").intentSender)
        }
    }

    /** Status callbacks from Android (see InstallReceiver). */
    fun onStatus(context: Context, intent: Intent) {
        val c = context.applicationContext
        val run = intent.getLongExtra("run", 0)
        val op = intent.getStringExtra("op") ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val s = _state.value?.takeIf { it.run == run }
        if (s == null) {
            // finished after the screen was closed or Updrop was restarted: don't let missing game data go unnoticed
            if (op == "install" && status == PackageInstaller.STATUS_SUCCESS && intent.getBooleanExtra("data", false))
                Notifier.installer(c, "Installed without its game data", "Open Updrop and install the same file again to copy the game data.")
            return
        }
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    ?: return fail(c, run, InstallProblem("Android's prompt is missing", "The system asked for confirmation but sent nothing to show.", listOf("Tap Retry.", "Restart the phone if it happens again."), message))
                set(run) {
                    it.copy(
                        phase = Phase.CONFIRM, confirm = confirm, confirmSerial = it.confirmSerial + 1, progress = null,
                        log = it.log.settle() + LogLine(if (op == "uninstall") "Waiting for you to confirm the uninstall" else "Waiting for you to confirm the install", LineState.ACTIVE),
                    )
                }
                if (!uiVisible) Notifier.installer(c, "Confirm to continue", "Open Updrop to finish ${s.plan?.label ?: "the install"}")
            }
            PackageInstaller.STATUS_SUCCESS -> {
                if (op == "uninstall") {
                    line(run, "Old copy removed", LineState.OK)
                    set(run) { it.copy(phase = Phase.READING, confirm = null, conflict = null) }
                    job = scope.launch { copyAndCommit(c, run) }
                } else {
                    sessionId = -1
                    line(run, "Installed", LineState.OK)
                    job = scope.launch { copyData(c, run) }
                }
            }
            else -> {
                if (op == "uninstall") {
                    // the old app is still there; go back to the choice
                    set(run) { it.copy(phase = Phase.CONFLICT, uninstalling = false, confirm = null, log = it.log.settle() + LogLine("Uninstall cancelled", LineState.WARN)) }
                } else {
                    sessionId = -1
                    fail(c, run, InstallErrors.from(status, message, s.plan?.label ?: "app"))
                }
            }
        }
    }

    /** The user came back from Android's prompt and no answer has arrived: it is installing (or the prompt was swiped away). */
    fun promptClosed(serial: Int) {
        val s = _state.value ?: return
        if (s.phase != Phase.CONFIRM || s.confirmSerial != serial) return
        set(s.run) { it.copy(phase = Phase.INSTALLING, uninstalling = it.uninstalling) }
    }

    /** OBB game data goes in after the app is installed. */
    private suspend fun copyData(c: Context, run: Long) {
        try {
            copyDataInner(c, run)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            InstallService.stop(c)
            set(run) { it.copy(phase = Phase.DONE, progress = 1f, detail = "", confirm = null, log = it.log.settle(LineState.ERROR),
                warning = "The app is installed, but its game data couldn't be copied (${e.message}). Free up space, then install the same file again.") }
        }
    }

    private suspend fun copyDataInner(c: Context, run: Long) {
        val plan = _state.value?.plan ?: return
        val file = local
        var warning: String? = null
        if (plan.obbs.isNotEmpty() && file != null) {
            set(run) { it.copy(phase = Phase.DATA, progress = 0f, confirm = null) }
            if (plan.apkBytes + plan.obbBytes > BIG) InstallService.start(c, plan.label)
            val total = plan.obbBytes.coerceAtLeast(1)
            var done = 0L
            ZipFile(file).use { z ->
                for (obb in plan.obbs) {
                    line(run, "Copying game data ${obb.fileName}")
                    val dir = File(Environment.getExternalStorageDirectory(), "Android/obb/${plan.packageName}")
                    val target = File(dir, obb.fileName)
                    val tmp = File(dir, obb.fileName + ".tmp")
                    try {
                        dir.mkdirs()
                        z.getInputStream(z.getEntry(obb.entry)).use { src -> tmp.outputStream().use { done = pump(run, src, it, done, total) } }
                        if (tmp.length() != obb.size) error("Size mismatch")
                        target.delete()
                        if (!tmp.renameTo(target)) error("Rename failed")
                        line(run, "Game data in place", LineState.OK)
                    } catch (e: CancellationException) {
                        tmp.delete(); throw e
                    } catch (e: Exception) {
                        tmp.delete()
                        line(run, "Android blocked the game-data folder; saving a copy to Download", LineState.WARN)
                        val saved = DownloadsExport.save(c, { z.getInputStream(z.getEntry(obb.entry)) }, obb.fileName, "Updrop/obb/${plan.packageName}")
                        warning = if (saved)
                            "The app is installed, but Android wouldn't let Updrop place its game data. It is saved in Download/Updrop/obb/${plan.packageName}. Move it to Android/obb/${plan.packageName} with a file manager or from a PC over USB. Restarting Updrop and installing again can also fix it."
                        else "The app is installed, but its game data couldn't be written (${e.message}). Check free space and install again."
                    }
                }
            }
        }
        InstallService.stop(c)
        set(run) { it.copy(phase = Phase.DONE, progress = 1f, detail = "", warning = warning, confirm = null, log = it.log.settle()) }
        if (!uiVisible) Notifier.installer(c, "${plan.label} installed", warning ?: "Version ${plan.versionName}")
        cleanCache(c)
    }

    // ───────────────────────────── helpers ─────────────────────────────

    private suspend fun resolve(c: Context, run: Long): File = when (val src = source) {
        is Source.Path -> src.file
        is Source.Content -> {
            val total = lengthOf(c, src.uri)
            set(run) { it.copy(phase = Phase.READING, progress = if (total > 0) 0f else null) }
            // not in cacheDir: Android empties caches when storage runs low, possibly mid-install
            val out = File(c.filesDir, "incoming").apply { mkdirs(); listFiles()?.forEach { it.delete() } }.resolve("package.bin")
            line(run, "Importing the file")
            val input = c.contentResolver.openInputStream(src.uri) ?: throw InstallProblem("The file can't be opened", "The app that shared it didn't grant access.", listOf("Use “Install a file” in Updrop and pick it there."))
            input.use { i -> out.outputStream().use { o -> pump(run, i, o, 0, total.coerceAtLeast(1), total > 0) } }
            set(run) { it.copy(progress = null, detail = "") }
            out
        }
        null -> error("No source")
    }

    private suspend fun pump(run: Long, input: InputStream, out: OutputStream, start: Long, total: Long, report: Boolean = true): Long {
        val buf = ByteArray(256 * 1024)
        var done = start
        var last = 0L
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            val now = System.currentTimeMillis()
            if (report && now - last > 90) {
                last = now
                set(run) { it.copy(progress = (done.toFloat() / total).coerceIn(0f, 1f), detail = "${size(done)} of ${size(total)}") }
            }
        }
        if (report) set(run) { it.copy(progress = (done.toFloat() / total).coerceIn(0f, 1f), detail = "${size(done)} of ${size(total)}") }
        return done
    }

    private suspend fun guard(c: Context, run: Long, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: InstallProblem) {
            fail(c, run, e)
        } catch (e: Exception) {
            val full = e.message.orEmpty().contains("ENOSPC") || e.message.orEmpty().contains("space", true)
            fail(
                c, run,
                if (full) InstallProblem("Not enough storage", "The phone ran out of space while copying.", listOf("Free up space, then tap Retry."), e.message)
                else InstallProblem("Something went wrong", "Updrop hit an unexpected error while preparing the install.", listOf("Tap Retry.", "If it keeps failing, copy the details and download the file again."), "${e.javaClass.simpleName}: ${e.message}"),
            )
        }
    }

    private fun fail(c: Context, run: Long, p: InstallProblem) {
        abandon(c)
        InstallService.stop(c)
        set(run) {
            it.copy(phase = Phase.FAILED, problem = p, progress = null, confirm = null, uninstalling = false, log = it.log.settle(LineState.ERROR) + LogLine(p.title, LineState.ERROR))
        }
        if (!uiVisible) Notifier.installer(c, "Install failed", p.title)
    }

    private fun abandon(c: Context) {
        if (sessionId >= 0) runCatching { c.packageManager.packageInstaller.abandonSession(sessionId) }
        sessionId = -1
    }

    private fun statusIntent(c: Context, run: Long, op: String): PendingIntent {
        val i = Intent(c, InstallReceiver::class.java).setAction(ACTION_STATUS).putExtra("run", run).putExtra("op", op)
            .putExtra("data", _state.value?.plan?.obbs?.isNotEmpty() == true)
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(c, (run % 1_000_000).toInt() * 2 + if (op == "install") 0 else 1, i, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    private fun set(run: Long, f: (InstallState) -> InstallState) = _state.update { if (it?.run == run) f(it) else it }

    private fun line(run: Long, text: String, state: LineState = LineState.ACTIVE) =
        set(run) { it.copy(log = it.log.settle() + LogLine(text, state)) }

    private fun List<LogLine>.settle(to: LineState = LineState.OK) = map { if (it.state == LineState.ACTIVE) it.copy(state = to) else it }

    private fun cleanCache(c: Context) {
        File(c.filesDir, "incoming").listFiles()?.forEach { it.delete() }
        File(c.cacheDir, "inspect").listFiles()?.forEach { it.delete() }
    }

    private fun nativeAbis(file: File): List<String> = runCatching {
        ZipFile(file).use { z -> z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.distinct().toList() }
    }.getOrDefault(emptyList())

    private fun nameOf(c: Context, src: Source): String = when (src) {
        is Source.Path -> src.file.name
        is Source.Content -> runCatching {
            c.contentResolver.query(src.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: src.uri.lastPathSegment?.substringAfterLast('/') ?: "package"
    }

    private fun lengthOf(c: Context, uri: Uri): Long = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)

    fun size(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
        else -> "%.0f KB".format(b / 1024.0)
    }
}
