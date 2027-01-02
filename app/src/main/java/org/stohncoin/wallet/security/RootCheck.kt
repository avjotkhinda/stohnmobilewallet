package org.stohncoin.wallet.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import org.stohncoin.wallet.BuildConfig
import java.io.File

/**
 * Evidence that a device is rooted or runs a custom build signed with test keys.
 *
 * The decision is a pure function of this data so the rule can be unit-tested on the JVM.
 */
data class RootEvidence(
    val suPaths: List<String> = emptyList(),
    val magiskPaths: List<String> = emptyList(),
    val rootPackages: List<String> = emptyList(),
    val buildTags: String? = null,
    val debuggable: Boolean = false
)

/**
 * Refuses to run on a rooted device.
 *
 * Detection is best effort: a concealed root can hide every indicator, so this is a deterrent,
 * not a guarantee. Android Keystore-backed keys and biometric authentication remain the real
 * protection for secrets.
 */
object RootCheck {
    /** Paths where a superuser binary is commonly installed. */
    val SU_PATHS: List<String> = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/sbin/su",
        "/vendor/bin/su",
        "/vendor/xbin/su",
        "/system/sd/xbin/su",
        "/system/bin/failsafe/su",
        "/data/local/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/su/bin/su"
    )

    /** Directories left by Magisk and similar root frameworks. */
    val MAGISK_PATHS: List<String> = listOf(
        "/sbin/.magisk",
        "/data/adb/magisk",
        "/data/adb/modules",
        "/cache/.disable_magisk",
        "/dev/.magisk.unblock",
        "/data/magisk"
    )

    /** Packages of common root managers. */
    val ROOT_PACKAGES: List<String> = listOf(
        "com.topjohnwu.magisk",
        "eu.chainfire.supersu",
        "com.koushikdutta.superuser",
        "com.noshufou.android.su",
        "com.thirdparty.superuser",
        "com.yellowes.su",
        "com.kingroot.kinguser",
        "com.kingo.root",
        "com.smedialink.oneclickroot",
        "com.zhiqupk.root.global"
    )

    /** Human-readable reasons why the evidence blocks the app. Empty when the device is allowed. */
    fun rootReasons(evidence: RootEvidence): List<String> = buildList {
        evidence.suPaths.forEach { add("su binary found: $it") }
        evidence.magiskPaths.forEach { add("Magisk path found: $it") }
        evidence.rootPackages.forEach { add("root manager package installed: $it") }
        evidence.buildTags?.takeIf { it.contains("test-keys") }
            ?.let { add("build signed with test keys (Build.TAGS=$it)") }
        if (evidence.debuggable) add("app is debuggable (possible tampering)")
    }

    /** True when the evidence shows a rooted device or a test-key build. */
    fun isRooted(evidence: RootEvidence): Boolean = rootReasons(evidence).isNotEmpty()

    // PackageManager queries are the expensive part of the check, so the node's 3-second sync
    // poll reuses one scan for PACKAGE_SCAN_TTL_NANOS instead of asking ten times per tick.
    private val pollPackageCache = RootPackageCache()

    /** Collects the root evidence this device exposes. */
    fun evidence(context: Context): RootEvidence = evidenceWith(installedRootPackages(context), context)

    /**
     * Evidence for the node's 3-second sync poll.
     *
     * The package scan is cached for [PACKAGE_SCAN_TTL_NANOS], while the su/Magisk paths and build
     * tags are read on every call. A root binary or directory that appears during sync is still
     * caught on the next poll; a root manager package is caught within the TTL.
     */
    fun evidenceForPoll(context: Context): RootEvidence =
        evidenceWith(pollPackageCache.rootPackages(System.nanoTime()) { installedRootPackages(context) }, context)

    /** Returns the reasons this device is blocked. Empty when the device is allowed. */
    fun rootReasons(context: Context): List<String> = rootReasons(evidence(context))

    /** True when this device is rooted or runs a test-key build. */
    fun isRooted(context: Context): Boolean = rootReasons(context).isNotEmpty()

    /** [isRooted] with the expensive package scan throttled for the sync poll. */
    fun isRootedForPoll(context: Context): Boolean = rootReasons(evidenceForPoll(context)).isNotEmpty()

    private fun evidenceWith(rootPackages: List<String>, context: Context? = null): RootEvidence = RootEvidence(
        suPaths = SU_PATHS.filter { File(it).exists() },
        magiskPaths = MAGISK_PATHS.filter { File(it).exists() },
        rootPackages = rootPackages,
        buildTags = Build.TAGS,
        debuggable = context != null && !BuildConfig.DEBUG &&
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    )

    private fun installedRootPackages(context: Context): List<String> {
        val manager = context.packageManager ?: return emptyList()
        return ROOT_PACKAGES.filter { name ->
            runCatching {
                @Suppress("DEPRECATION")
                manager.getPackageInfo(name, 0)
                true
            }.getOrDefault(false)
        }
    }
}

/** How long the sync poll reuses one root package scan before asking PackageManager again. */
internal const val PACKAGE_SCAN_TTL_NANOS = 30_000_000_000L

/**
 * Caches the last root package scan for [ttlNanos].
 *
 * A scan is reused only while the monotonic clock reading is inside the TTL. A clock that moves
 * backwards triggers a fresh scan instead of trusting an invalid cache age.
 */
internal class RootPackageCache(private val ttlNanos: Long = PACKAGE_SCAN_TTL_NANOS) {
    private var cached: List<String>? = null
    private var cachedAtNanos: Long = 0L

    @Synchronized
    fun rootPackages(nowNanos: Long, scan: () -> List<String>): List<String> {
        val previous = cached
        val age = nowNanos - cachedAtNanos
        if (previous != null && age >= 0L && age < ttlNanos) return previous
        return scan().also {
            cached = it
            cachedAtNanos = nowNanos
        }
    }
}
