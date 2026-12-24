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

    fun isRooted(context: Context): Boolean {
        if (isTestKeys(Build.TAGS)) return true
        if (hasSuBinary()) return true
        if (hasRootFiles()) return true
        val pm = context.packageManager
        if (hasRootPackage { pkg ->
                runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            }) return true
        return false
    }
}
