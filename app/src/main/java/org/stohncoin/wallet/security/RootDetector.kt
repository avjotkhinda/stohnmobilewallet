package org.stohncoin.wallet.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/** Detects whether the device is rooted. The wallet refuses to run on rooted devices. */
object RootDetector {
    private val suPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/sd/xbin/su",
        "/system/bin/failsafe/su", "/data/local/xbin/su", "/data/local/bin/su",
        "/data/local/su", "/su/bin/su"
    )

    private val rootPackages = listOf(
        "com.topjohnwu.magisk", "eu.chainfire.supersu", "com.koushikdutta.superuser",
        "com.thirdparty.superuser", "com.yellowes.su", "com.noshufou.android.su",
        "com.zachspong.temprootremovejb", "com.amphoras.hidemyroot"
    )

    private val rootFiles = listOf(
        "/system/app/Superuser.apk", "/sbin/.magisk", "/data/adb/magisk",
        "/data/adb/modules"
    )

    internal fun isTestKeys(tags: String?): Boolean = tags?.contains("test-keys") == true

    internal fun hasSuBinary(fileExists: (String) -> Boolean = { path -> File(path).exists() }): Boolean =
        suPaths.any(fileExists)

    internal fun hasRootFiles(fileExists: (String) -> Boolean = { path -> File(path).exists() }): Boolean =
        rootFiles.any(fileExists)

    internal fun hasRootPackage(installed: (String) -> Boolean): Boolean =
        rootPackages.any(installed)

    internal fun canExecuteSu(run: () -> Boolean = {
        runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("which", "su"))
            process.inputStream.bufferedReader().readText().trim().isNotEmpty()
        }.getOrDefault(false)
    }): Boolean = run()

    /** Public entry point used by the app; callers cannot bypass detection. */
    fun isRooted(context: Context): Boolean =
        isRootedImpl(Build.TAGS, { path -> File(path).exists() }) { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }

    /** Internal seam for tests; not part of the public API. */
    internal fun isRootedForTest(
        context: Context,
        tags: String? = Build.TAGS,
        fileExists: (String) -> Boolean = { path -> File(path).exists() },
        packageInstalled: (String) -> Boolean = { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }
    ): Boolean = isRootedImpl(tags, fileExists, packageInstalled)

    private fun isRootedImpl(
        tags: String?,
        fileExists: (String) -> Boolean,
        packageInstalled: (String) -> Boolean
    ): Boolean {
        if (isTestKeys(tags)) return true
        if (hasSuBinary(fileExists)) return true
        if (hasRootFiles(fileExists)) return true
        if (hasRootPackage(packageInstalled)) return true
        return false
    }
}
