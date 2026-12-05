package app.updrop.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import app.updrop.data.Signer
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** A problem the user can read: what happened, and what to try. */
class InstallProblem(val title: String, val explanation: String, val tips: List<String> = emptyList(), val raw: String? = null) :
    Exception(title)

/** One APK that goes into the install session: a zip entry, or the file itself when [entry] is null. */
data class ApkPart(val entry: String?, val name: String, val size: Long)

data class ObbPart(val entry: String, val fileName: String, val size: Long)

/** Everything learned about a package file before installing it. */
data class PackagePlan(
    val format: String,                 // "APK", "APKS", "XAPK", "APKM", "ZIP"
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val signer: String?,
    val parts: List<ApkPart>,           // base first
    val obbs: List<ObbPart>,
    val notes: List<String>,            // what was chosen / skipped, for the log
) {
    val apkBytes: Long get() = parts.sumOf { it.size }
    val obbBytes: Long get() = obbs.sumOf { it.size }
}

/**
 * Reads .apk, .apks (SAI flat or bundletool), .xapk (APKPure), .apkm (APKMirror) and plain .zip files
 * that carry APKs, and picks the split APKs this phone needs.
 */
object PackageReader {
    private val abiTokens = mapOf("arm64_v8a" to "arm64-v8a", "armeabi_v7a" to "armeabi-v7a", "armeabi" to "armeabi", "x86_64" to "x86_64", "x86" to "x86")
    private val densities = mapOf("ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240, "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640)

    fun read(context: Context, file: File, displayName: String): PackagePlan {
        if (!file.canRead() || file.length() == 0L) throw InstallProblem(
            "The file can't be read", "It is empty or was moved or deleted.", listOf("Download it again, then retry."),
        )
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val zip = try {
            ZipFile(file)
        } catch (e: Exception) {
            throw notAZip(ext, e)
        }
        zip.use { z ->
            val names = try {
                z.entries().asSequence().filter { !it.isDirectory }.toList()
            } catch (e: Exception) {
                throw notAZip(ext, e)
            }
            // a plain APK is a zip with a manifest at its root
            if (z.getEntry("AndroidManifest.xml") != null) return single(context, file, displayName)
            return bundle(context, z, names, ext)
        }
    }

    private fun notAZip(ext: String, e: Exception): InstallProblem = when {
        ext == "apkm" -> InstallProblem(
            "This .apkm is encrypted", "Older APKMirror bundles are encrypted and only APKMirror's own app can open them.",
            listOf("Install it with “APKMirror Installer”.", "Or get an .apk / .apks version of this app."), e.message,
        )
        ext == "rar" || ext == "7z" -> InstallProblem(
            "Not an installable file", ".$ext archives are usually game data, not an app.",
            listOf("Extract it with a file manager such as ZArchiver.", "Farsroid's archive password is usually www.farsroid.com."), e.message,
        )
        else -> InstallProblem(
            "The file is damaged or incomplete", "It can't be opened as an app package, usually because the download stopped early.",
            listOf("Delete it and download it again.", "Check that the phone has free space.", "If a VPN or filter returned a web page instead of the file, switch networks."), e.message,
        )
    }

    private fun single(context: Context, file: File, displayName: String): PackagePlan {
        val info = archive(context, file) ?: throw InstallProblem(
            "Android can't parse this APK", "The package inside is broken, or it needs a newer Android than this phone runs.",
            listOf("Download it again.", "Check the “required Android” version on the Farsroid page."),
        )
        return plan(context, "APK", info, file, listOf(ApkPart(null, displayName, file.length())), emptyList(), emptyList())
    }

    private fun bundle(context: Context, z: ZipFile, entries: List<ZipEntry>, ext: String): PackagePlan {
        var apks = entries.filter { it.name.endsWith(".apk", true) }
        val notes = mutableListOf<String>()
        if (apks.isEmpty()) throw InstallProblem(
            "No app inside this file", "This archive holds no APK, so it is probably game data or a patch.",
            listOf("Extract it with a file manager such as ZArchiver and follow the page's instructions.", "Farsroid's archive password is usually www.farsroid.com."),
        )
        // bundletool layout: install splits/, never standalones/
        val splitsDir = apks.filter { it.name.startsWith("splits/") }
        if (splitsDir.isNotEmpty()) { apks = splitsDir; notes += "Bundletool layout: using the split APKs" }
        else if (apks.all { it.name.startsWith("standalones/") }) {
            val one = apks.firstOrNull { it.name.endsWith("universal.apk") } ?: apks.maxBy { it.size }
            apks = listOf(one)
        }

        val manifest = entries.firstOrNull { it.name == "manifest.json" }?.let {
            runCatching { JSONObject(z.getInputStream(it).use { s -> s.readBytes().decodeToString() }) }.getOrNull()
        }
        // split id per entry: the XAPK manifest when there is one, otherwise the file name
        val ids = mutableMapOf<String, String>()
        manifest?.optJSONArray("split_apks")?.let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).let { ids[it.optString("file")] = it.optString("id") }
        }
        fun idOf(e: ZipEntry) = ids[e.name] ?: e.name.substringAfterLast('/').removeSuffix(".apk")

        val base = apks.firstOrNull { ids[it.name] == "base" }
            ?: apks.firstOrNull { it.name.substringAfterLast('/') in setOf("base.apk", "base-master.apk") }
            ?: apks.firstOrNull { manifest != null && it.name == manifest.optString("package_name") + ".apk" }
            ?: apks.filter { classify(idOf(it)).first == Kind.OTHER }.maxByOrNull { it.size }
            ?: apks.maxBy { it.size }

        val chosen = selectSplits(context, apks.filter { it != base }, ::idOf, notes)

        // base must be a real file for Android to parse it
        val tmp = File(context.cacheDir, "inspect").apply { mkdirs() }.resolve("base.apk")
        val info = try {
            extract(z, base, tmp)
            archive(context, tmp) ?: throw InstallProblem(
                "Android can't parse the main APK", "The base package inside this ${ext.uppercase()} is broken or needs a newer Android.",
                listOf("Download it again."),
            )
        } catch (e: ZipException) {
            throw if (e.message?.contains("encrypt", true) == true) InstallProblem(
                "This archive is password-protected", "Updrop can't open encrypted files.",
                listOf("Extract it with ZArchiver (Farsroid's password is usually www.farsroid.com), then install the APK inside.", "Encrypted .apkm files need APKMirror Installer."), e.message,
            ) else notAZip(ext, e)
        }

        val obbs = entries.filter { it.name.endsWith(".obb", true) }.map { ObbPart(it.name, it.name.substringAfterLast('/'), it.size) }
        val format = when {
            ext in setOf("apks", "xapk", "apkm") -> ext.uppercase()
            manifest != null -> "XAPK"
            else -> "ZIP"
        }
        val parts = (listOf(base) + chosen).map { ApkPart(it.name, it.name.substringAfterLast('/'), it.size) }
        return plan(context, format, info, tmp, parts, obbs, notes).also { tmp.delete() }
    }

    private enum class Kind { ABI, DENSITY, LANGUAGE, OTHER }

    /** "split_config.arm64_v8a", "config.xxhdpi", "base-en", "feature.config.fr" -> kind + token. */
    private fun classify(id: String): Pair<Kind, String> {
        val token = (if (id.contains("config.")) id.substringAfterLast("config.") else id.substringAfterLast('-', "")).lowercase()
        return when {
            token.replace('-', '_') in abiTokens -> Kind.ABI to token.replace('-', '_')
            token in densities -> Kind.DENSITY to token
            id.contains("config.") && token.matches(Regex("""[a-z]{2,3}(_r?[a-z0-9]{2,4})?""")) -> Kind.LANGUAGE to token
            else -> Kind.OTHER to token
        }
    }

    /** One CPU split, one screen-density split, every language and feature split. When unsure, include. */
    private fun selectSplits(context: Context, splits: List<ZipEntry>, idOf: (ZipEntry) -> String, notes: MutableList<String>): List<ZipEntry> {
        val classed = splits.map { it to classify(idOf(it)) }
        val abiSplits = classed.filter { it.second.first == Kind.ABI }
        val wantAbi = Build.SUPPORTED_ABIS.firstOrNull { abi -> abiSplits.any { abiTokens[it.second.second] == abi } }
        if (abiSplits.isNotEmpty() && wantAbi == null) throw InstallProblem(
            "Built for a different processor",
            "This bundle only has code for ${abiSplits.mapNotNull { abiTokens[it.second.second] }.distinct().joinToString()}. This phone runs ${Build.SUPPORTED_ABIS.joinToString()}.",
            listOf("Pick the file marked for your CPU on the Farsroid page (usually ARM64)."),
        )
        val dpi = context.resources.displayMetrics.densityDpi
        val densityTokens = classed.filter { it.second.first == Kind.DENSITY }.map { it.second.second }.distinct()
        val wantDensity = densityTokens.filter { densities.getValue(it) >= dpi }.minByOrNull { densities.getValue(it) }
            ?: densityTokens.maxByOrNull { densities.getValue(it) }
        val chosen = classed.filter { (_, c) ->
            when (c.first) {
                Kind.ABI -> abiTokens[c.second] == wantAbi
                Kind.DENSITY -> c.second == wantDensity
                else -> true
            }
        }.map { it.first }
        wantAbi?.let { notes += "CPU split: $it" }
        wantDensity?.let { notes += "Screen split: $it" }
        val skipped = splits.size - chosen.size
        if (skipped > 0) notes += "Skipped $skipped split${if (skipped > 1) "s" else ""} made for other phones"
        return chosen
    }

    fun extract(z: ZipFile, e: ZipEntry, out: File) {
        z.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it, 256 * 1024) } }
    }

    private fun archive(context: Context, file: File): PackageInfo? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
    }.getOrNull()

    private fun plan(context: Context, format: String, info: PackageInfo, apk: File, parts: List<ApkPart>, obbs: List<ObbPart>, notes: List<String>): PackagePlan {
        val ai = info.applicationInfo
        ai?.sourceDir = apk.absolutePath
        ai?.publicSourceDir = apk.absolutePath
        val label = runCatching { ai?.loadLabel(context.packageManager)?.toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: info.packageName
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        return PackagePlan(
            format = format, packageName = info.packageName, label = label,
            versionName = info.versionName ?: code.toString(), versionCode = code,
            minSdk = ai?.minSdkVersion ?: 1, targetSdk = ai?.targetSdkVersion ?: Build.VERSION.SDK_INT,
            signer = Signer.archive(context, apk.absolutePath)?.signer,
            parts = parts, obbs = obbs, notes = notes,
        )
    }
}
