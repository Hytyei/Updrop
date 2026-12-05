package app.updrop.install

import android.content.pm.PackageInstaller

/** Turns Android's install status into plain words and things to try. */
object InstallErrors {
    fun from(status: Int, message: String?, appName: String): InstallProblem {
        val m = message.orEmpty()
        val token = Regex("""INSTALL_[A-Z_]+""").find(m)?.value.orEmpty()
        fun p(title: String, why: String, vararg tips: String) = InstallProblem(title, why, tips.toList(), message)
        return when {
            token == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || token == "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" || m.contains("signatures do not match", true) ->
                p("Signed with a different key", "The $appName on your phone and this file were signed by different people, so Android won't update one with the other.",
                    "Pick the file with the “same signing key” label.", "Or uninstall $appName first. This erases its data.")
            token == "INSTALL_FAILED_VERSION_DOWNGRADE" ->
                p("Older than what you have", "Android doesn't install an older version over a newer one.", "Download a newer version.", "Or uninstall $appName first. This erases its data.")
            token == "INSTALL_FAILED_INSUFFICIENT_STORAGE" || status == PackageInstaller.STATUS_FAILURE_STORAGE ->
                p("Not enough storage", "Android ran out of space while installing.", "Free up space (about twice the file size), then retry.")
            token == "INSTALL_FAILED_NO_MATCHING_ABIS" ->
                p("Built for a different processor", "The app's native code doesn't run on this CPU.", "Download the file marked for your CPU (usually ARM64).")
            token == "INSTALL_FAILED_MISSING_SPLIT" ->
                p("A piece of the app is missing", "This bundle doesn't contain every split APK the app needs.", "Download the bundle again.", "Or pick a universal .apk of this app.")
            token == "INSTALL_FAILED_OLDER_SDK" ->
                p("Needs a newer Android", "This version of $appName requires a newer Android than your phone runs.", "Look for an older version that supports your Android.")
            token == "INSTALL_FAILED_DEPRECATED_SDK_VERSION" ->
                p("Made for a very old Android", "Your Android blocks apps built for old versions for security reasons.", "Look for a newer version of the app.")
            token.startsWith("INSTALL_PARSE_FAILED") || token == "INSTALL_FAILED_INVALID_APK" || status == PackageInstaller.STATUS_FAILURE_INVALID ->
                p("The package is broken", "Android rejected the file: it is damaged, unsigned, or its parts don't belong together.", "Delete it and download it again.", "Try another file from the same page.")
            token == "INSTALL_FAILED_DUPLICATE_PERMISSION" ->
                p("Clashes with another app", "Another installed app already owns a permission this one declares, often a different flavour or clone of it.", "Uninstall the other version first.")
            token == "INSTALL_FAILED_CONFLICTING_PROVIDER" ->
                p("Clashes with another app", "Another installed app already uses the same internal name.", "Uninstall the other version or clone first.")
            token == "INSTALL_FAILED_TEST_ONLY" ->
                p("Test build", "This APK is marked as test-only and can't be installed normally.", "Get a release build of the app.")
            token == "INSTALL_FAILED_USER_RESTRICTED" ->
                p("Your phone blocked the install", "A system or parental restriction refused it.", "On Xiaomi/Redmi: Developer options › “Install via USB” and the security prompts.", "Check parental controls or a work profile.")
            status == PackageInstaller.STATUS_FAILURE_BLOCKED || token == "INSTALL_FAILED_VERIFICATION_FAILURE" ->
                p("Blocked by a security check", "Android or Play Protect stopped this install.", "Read the Play Protect message: modified (mod) apps are often flagged. Only continue if you trust the file.")
            status == PackageInstaller.STATUS_FAILURE_ABORTED ->
                p("Install cancelled", "The install was cancelled before it finished.", "Tap Retry and confirm the Android prompt.")
            status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
                p("Conflicts with an installed app", "Something already on the phone prevents this install.", "Uninstall the existing $appName first. This erases its data.")
            status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                p("Not compatible with this phone", "The app needs hardware or system features your phone doesn't have.", "Try another version or flavour.")
            else ->
                p("Install failed", "Android didn't say why in plain words; the technical message is below.", "Retry once.", "Restart the phone and try again.", "Try another file from the same page.")
        }
    }
}
