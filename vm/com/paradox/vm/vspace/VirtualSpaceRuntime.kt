/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProvider
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.system.Os
import android.util.Log
import android.util.SparseArray
import android.webkit.WebView
import dalvik.system.PathClassLoader
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Core Full-Screen Android Virtual Space runtime executing inside isolated :vp0..:vp3 processes.
 */
object VirtualSpaceRuntime {
    private const val TAG = "ParadoxVSpace"

    const val EXTRA_VM_ID = "paradox.vspace.VM_ID"
    const val EXTRA_GUEST_PKG = "paradox.vspace.GUEST_PKG"
    const val EXTRA_GUEST_LABEL = "paradox.vspace.GUEST_LABEL"
    const val EXTRA_APK_PATH = "paradox.vspace.APK_PATH"
    const val EXTRA_SPLIT_PATHS = "paradox.vspace.SPLIT_PATHS"
    const val EXTRA_LIB_DIR = "paradox.vspace.LIB_DIR"
    const val EXTRA_DATA_DIR = "paradox.vspace.DATA_DIR"
    const val EXTRA_TARGET_ACTIVITY = "paradox.vspace.TARGET_ACTIVITY"
    const val EXTRA_SLOT = "paradox.vspace.SLOT"

    const val EXTRA_STUB_TARGET_INTENT = "paradox.vspace.STUB_TARGET_INTENT"
    const val EXTRA_STUB_TARGET_ACTIVITY_INFO = "paradox.vspace.STUB_TARGET_INFO"

    /**
     * Milestone 26: Carried by cross-guest stub launches whose target Activity belongs to a DIFFERENT
     * VM-installed guest than the hosting slot process (e.g. microG's org.microg.gms.auth.consent.
     * ConsentSignInActivity / org.microg.gms.auth.login.LoginActivity launched from a game slot or
     * from :vgms). The guest-less slot stub uses it to bootstrap the target guest APK in-place
     * instead of dismissing the sign-in screen (which left games stuck on loading forever!).
     */
    const val EXTRA_STUB_TARGET_GUEST_PKG = "paradox.vspace.STUB_TARGET_GUEST_PKG"

    @Volatile var hostPackageName: String = "com.paradox.vm"
    @Volatile var hostUid: Int = runCatching { Process.myUid() }.getOrDefault(0)
    @Volatile var currentProcessName: String = ""
    @Volatile var hiddenApiUnlocked: Boolean = false
    @Volatile var webViewSuffixSet: Boolean = false

    @Volatile var activeGuest: LoadedGuestApp? = null
    @Volatile var activeSlot: Int = 0
    @Volatile var activeVmSdcardDir: String = ""
    @Volatile var activeVmBinDir: String = ""
    @Volatile var activeGuestAbiMismatch: String = ""

    data class LocalProviderEntry(
        val info: ProviderInfo,
        val provider: ContentProvider,
        val iProvider: Any,
    )

    data class LocalServiceEntry(
        val className: String,
        val token: Binder,
        val service: Service,
        val boundIntents: MutableMap<Any, Pair<ComponentName, Intent>> = LinkedHashMap(),
    )

    /**
     * In-process registry of initialized guest ContentProviders keyed by authority.
     * Routes ContentResolver queries (e.g. microG SettingsProvider, FileProvider, WorkManager,
     * UmengMessageProvider) directly to the guest's live ContentProvider via AMS.getContentProvider!
     */
    val localProviders = ConcurrentHashMap<String, LocalProviderEntry>()

    /**
     * In-process registry of running guest Services keyed by normalized class name.
     * Executes microG CheckinService, McsService, DummyService, and guest local Services natively
     * inside :vpX instead of stubbing them out!
     */
    val localServices = ConcurrentHashMap<String, LocalServiceEntry>()
    val localServiceTokens = ConcurrentHashMap<IBinder, String>()
    private val serviceStartIdSeq = AtomicInteger(1)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Multi-package companion registry used inside `:vgms` (`VirtualMicroGHostService`) so
     * `com.google.android.gms` and `com.android.vending` run together cleanly in one process.
     */
    val companionPackages = ConcurrentHashMap<String, LoadedGuestApp>()

    /**
     * PackageInfo metadata cache for cross-package visibility:
     *  - In `:vgms`: caches authentic `PackageInfo` + X.509 signatures for calling guest apps
     *    (e.g., Modern Ops `com.edkongames.mobs`, Qwen Studio) so microG LicensingService &
     *    AuthManager verify caller signatures and versionCode accurately.
     *  - In `:vpX`: caches VM-installed `com.google.android.gms` & `com.android.vending`
     *    PackageInfo with spoofed Google signatures so GoogleApiAvailability & Play checks pass!
     */
    val externalPackageInfos = ConcurrentHashMap<String, PackageInfo>()

    @Volatile var lastBridgeCallerPkg: String = ""
    /**
     * Milestone 18: Maps incoming `:vpX` caller PID -> guest packageName inside `:vgms`.
     * Used by `AmsInvocationHandler` (`getRunningAppProcesses`) so microG's
     * `PackageUtils.packageFromProcessId(ctx, callingPid)` resolves the real guest package
     * instead of `com.paradox.vm` (fixes Takashi AdRequestService crash & Modern Ops GMS hang!).
     */
    val bridgeCallerPidToPkg = ConcurrentHashMap<Int, String>()
    @Volatile var activeGuestActionIndex: ApkIntentFilterParser.ComponentActionIndex? = null
    /** Milestone 21: alias class name -> real targetActivity class name (e.g. Chrome Main -> ChromeLauncherActivity). */
    val activeGuestAliases = ConcurrentHashMap<String, String>()
    @Volatile var companionServiceResolver: ((Intent?) -> Pair<LoadedGuestApp, ServiceInfo>?)? = null
    @Volatile var companionServiceStarter: ((Intent, ServiceInfo) -> ComponentName)? = null
    @Volatile var companionServiceBinder: ((Intent, ServiceInfo, Any?) -> Int)? = null

    /**
     * Pure JVM-testable Root Stealth heuristic:
     * Native Unity / Unreal / PairIP / anti-cheat games self-terminate (SIGKILL) if `su` appears
     * in PATH. Automatically hides virtual-root `su` from PATH for those games while keeping
     * Virtual Root (uid=0 `su`) active for root checkers, shells, and utility apps.
     */
    private val ROOT_STEALTH_NATIVE_LIBS = setOf(
        "libpairipcore.so",
        "libunity.so",
        "libil2cpp.so",
        "libmain.so",
        "libue4.so",
        "libunreal.so",
        "libanogs.so",
        "libtersafe.so",
        "libjiagu.so",
        "libdexprotector.so",
    )

    internal fun shouldUseRootStealth(nativeLibNames: Collection<String>, guestPkg: String): Boolean {
        val pkgLow = guestPkg.lowercase()
        if (pkgLow.contains("rootcheck") || pkgLow.contains("termux") || pkgLow.contains("superuser") || pkgLow.contains("magisk")) {
            return false
        }
        return nativeLibNames.any { it.lowercase() in ROOT_STEALTH_NATIVE_LIBS }
    }

    /**
     * m46: host CPU contention probe used by the render watchdog before it declares a stall.
     *
     * Field data (2026-12-03 00:54): Zombie Catchers' splash probe fired while :vp1 was booting
     * PairIP-inside-Unity and a third slot was spawning. A guest that is merely slow because
     * another guest is saturating the cores must not be labelled "hung" — that was the m45
     * watchdog's remaining false positive.
     *
     * Pure JVM-testable over load/counters so the threshold logic is covered by unit tests.
     */
    internal fun isCpuContended(loadAverage1m: Double, availableProcessors: Int, guestSlotCount: Int): Boolean {
        if (availableProcessors <= 0) return false
        val perCore = loadAverage1m / availableProcessors
        // With one guest in flight a busy core may simply be that guest working through its own
        // startup, so only a clearly oversubscribed host counts. As soon as a second slot exists the
        // load cannot all be attributed to the guest we are judging, so one full core per core is
        // already enough to make a "stalled" verdict unsafe. A third slot lowers nothing further —
        // load is already normalised by core count.
        val bar = if (guestSlotCount >= 2) 1.0 else 1.5
        return perCore >= bar
    }

    internal fun isDeviceCpuContended(context: Context): Boolean = runCatching {
        val load = java.io.File("/proc/loadavg").takeIf { it.isFile }
            ?.readText()?.trim()?.substringBefore(' ')?.toDoubleOrNull()
            ?: return@runCatching false
        isCpuContended(
            loadAverage1m = load,
            availableProcessors = Runtime.getRuntime().availableProcessors(),
            guestSlotCount = StubActivityRegistry.RenderTracker.snapshot().size,
        )
    }.getOrDefault(false)

    internal fun describeCpuContention(context: Context): String = runCatching {
        val load = java.io.File("/proc/loadavg").takeIf { it.isFile }
            ?.readText()?.trim()?.substringBefore(' ')?.toDoubleOrNull() ?: 0.0
        "load average ${"%.2f".format(load)} over ${Runtime.getRuntime().availableProcessors()} cores"
    }.getOrDefault("host CPU load unknown")

    /**
     * m45: pure JVM-testable shield decision for background-thread failures that are NOT fatal to
     * the guest session. Deliberately narrow: only the null/obfuscated-member-name reflection
     * failure produced by VMP/anti-tamper guests (e.g. PairIP `vmencryption` rewriting its own
     * classes while ART still holds the original dex names). Main-thread instances still crash —
     * those genuinely abort startup and must be visible.
     */
    internal fun shouldIgnoreBackgroundCrash(root: Throwable): Boolean =
        VirtualSpaceDebugger.isObfuscatedMemberNameFailure(root)

    internal const val PRIVATE_FLAG_ISOLATED_SPLIT_LOADING = 1 shl 15

    /**
     * Pure JVM-testable check for Android `isolatedSplits="true"` apps (e.g., Google Chrome with
     * `SplitCompatAppComponentFactory` and `split_chrome.apk`).
     *
     * Such apps MUST keep ONLY `base.apk` in their base ClassLoader (`A`) so `LoadedApk`'s
     * `SplitDependencyLoaderImpl` loads feature DEX splits (`split_chrome.apk`) into a child
     * ClassLoader (`B`, parent = `A`). Merging `split_chrome.apk` into `A` causes Chromium's
     * `ChromeBaseAppCompatActivity` to crash with `ClassLoader mismatch detected` (`A != B`).
     */
    internal fun usesIsolatedSplits(appComponentFactory: String?, privateFlags: Int): Boolean {
        if ((privateFlags and PRIVATE_FLAG_ISOLATED_SPLIT_LOADING) != 0) return true
        val acf = appComponentFactory?.trim().orEmpty()
        return acf.contains("SplitCompatAppComponentFactory")
    }

    /**
     * Returns the true ABI of the CURRENT running process (arm64-v8a / x86_64 in 64-bit processes,
     * armeabi-v7a / x86 in 32-bit processes — even when a 32-bit APK runs on a 64-bit phone!).
     */
    fun currentProcessAbi(): String {
        val is64 = runCatching { Process.is64Bit() }.getOrDefault(true)
        return if (is64) {
            Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: "arm64-v8a"
        } else {
            Build.SUPPORTED_32_BIT_ABIS.firstOrNull() ?: "armeabi-v7a"
        }
    }

    fun currentProcessLibSubdir(): String = when (currentProcessAbi()) {
        "arm64-v8a" -> "lib/arm64"
        "x86_64" -> "lib/x86_64"
        "armeabi-v7a", "armeabi" -> "lib/arm"
        "x86" -> "lib/x86"
        else -> "lib/arm64"
    }

    data class PreloadedGuest(
        val vmId: String,
        val resolvedPkg: String,
        val guestLabel: String,
        val apkPath: String,
        val validSplitPaths: Array<String>,
        val splitIndex: ApkFastCache.SplitIndex,
        val nativeDir: File,
        val dataRoot: File,
        val vmSdcardDir: String,
        val vmBinDir: String,
        val apkNativeAbis: List<String>,
        val pkgInfo: PackageInfo,
        val appInfo: ApplicationInfo,
        val bootClassLoader: ClassLoader,
        val guestClassLoader: ClassLoader,
        val actMap: Map<String, ActivityInfo>,
        val svcMap: Map<String, ServiceInfo>,
        val recvMap: Map<String, ActivityInfo>,
        val providers: List<ProviderInfo>,
        val launcherAct: String,
        val hostApkBound: Boolean,
        val isIsolatedSplits: Boolean,
        val tStartMs: Long,
        val tManifestMs: Long,
        val tSigsMs: Long,
        val tClMs: Long,
    )

    data class LoadedGuestApp(
        val vmId: String,
        val packageName: String,
        val label: String,
        val apkPath: String,
        val splitPaths: Array<String>,
        val libDir: String,
        val dataDir: String,
        val vmSdcardDir: String,
        val vmBinDir: String,
        val apkNativeAbis: List<String> = emptyList(),
        val packageInfo: PackageInfo,
        val applicationInfo: ApplicationInfo,
        val classLoader: ClassLoader,
        val loadedApk: Any,
        val resources: Resources?,
        val iconBitmap: Bitmap?,
        val application: Application?,
        val appComponentFactory: Any?,
        val activities: Map<String, ActivityInfo>,
        val services: Map<String, ServiceInfo>,
        val receivers: Map<String, ActivityInfo> = emptyMap(),
        val providers: List<ProviderInfo>,
        val launcherActivity: String,
    )

    data class ReadinessProbe(
        val ok: Boolean,
        val hiddenApiOk: Boolean,
        val activityThreadOk: Boolean,
        val mHOk: Boolean,
        val mPackagesOk: Boolean,
        val atmsOk: Boolean,
        val pmOk: Boolean,
        val clientTxOk: Boolean,
        val summary: String,
    )

    fun initProcess(base: Context, processName: String) {
        hostPackageName = base.packageName
        hostUid = Process.myUid()
        currentProcessName = processName
        VirtualSpaceDebugger.init(base, processName)
        unlockHiddenApis()
        if ((isVirtualProcess(processName) || isMicroGHostProcess(processName) || isChildProcess(processName) || isBrowserProcess(processName)) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !webViewSuffixSet) {
            val suffix = processName.substringAfterLast(':', "vp0").replace(Regex("[^A-Za-z0-9_]"), "_")
            runCatching {
                WebView.setDataDirectorySuffix(suffix)
                webViewSuffixSet = true
                VirtualSpaceDebugger.log("INIT", "Process $processName initialized (WebView suffix=$suffix, hiddenApi=$hiddenApiUnlocked)", base)
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("INIT", "WebView.setDataDirectorySuffix($suffix) skipped: ${err.message}", base)
            }
        }

        // m45: main process only — release guest slots that launched but never drew a frame.
        // Runs off the critical path (first launch, then every 20s) so nothing GUI-related is
        // delayed by it, and it silently no-ops while no slot is past its deadline.
        if (processName == base.packageName) {
            scheduleLateLoaderWatchdog(base.applicationContext ?: base)
        }
    }

    @Volatile private var lateLoaderWatchdogStarted = false

    private fun scheduleLateLoaderWatchdog(context: Context) {
        if (lateLoaderWatchdogStarted) return
        lateLoaderWatchdogStarted = true
        runCatching {
            val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "paradox-late-loader").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
            }
            executor.scheduleWithFixedDelay(
                {
                    runCatching {
                        VirtualSpaceLauncher.reapStalledSlots(
                            context,
                            StubActivityRegistry.RenderTracker.snapshot(),
                        )
                    }
                },
                20L,
                20L,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("LATE_LOADER", "Watchdog scheduling failed: ${err.message}", context)
        }
    }

    fun unlockHiddenApis(): Boolean {
        if (hiddenApiUnlocked) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            hiddenApiUnlocked = true
            return true
        }
        val ok = runCatching {
            HiddenApiBypass.addHiddenApiExemptions("")
            true
        }.getOrElse { err ->
            Log.w(TAG, "HiddenApiBypass failed: ${err.message}")
            false
        }
        hiddenApiUnlocked = ok
        return ok
    }

    fun isVirtualProcess(processName: String): Boolean = processName.contains(":vp")

    fun isMicroGHostProcess(processName: String): Boolean = processName.endsWith(":vgms")

    fun isChildProcess(processName: String): Boolean = processName.contains(":vc")

    fun isBrowserProcess(processName: String): Boolean = processName.endsWith(":vbrowser")

    @SuppressLint("PrivateApi")
    fun probeReadiness(): ReadinessProbe {
        val hiddenOk = unlockHiddenApis()
        val atClass = VirtualSpaceReflect.findClass("android.app.ActivityThread")
        val atObj = atClass?.let {
            VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(it, "currentActivityThread"))
        }
        val mH = atObj?.let { VirtualSpaceReflect.getField(it, "mH") }
        val mPackages = atObj?.let { VirtualSpaceReflect.getField(it, "mPackages") }
        val atmsSingleton = VirtualSpaceReflect.findClass("android.app.ActivityTaskManager")
            ?.let { VirtualSpaceReflect.getStaticField(it, "IActivityTaskManagerSingleton") }
        val sPm = atClass?.let { VirtualSpaceReflect.getStaticField(it, "sPackageManager") }
        val txClass = VirtualSpaceReflect.findClass("android.app.servertransaction.ClientTransaction")
        val launchItemClass = VirtualSpaceReflect.findClass("android.app.servertransaction.LaunchActivityItem")
        val hasTxField = txClass != null && (
            VirtualSpaceReflect.findField(txClass, "mActivityCallbacks") != null ||
                VirtualSpaceReflect.findField(txClass, "mTransactionItems") != null
            )
        val hasLaunchIntent = launchItemClass != null &&
            VirtualSpaceReflect.findField(launchItemClass, "mIntent") != null &&
            VirtualSpaceReflect.findField(launchItemClass, "mInfo") != null
        val clientTxOk = hasTxField && hasLaunchIntent

        val allOk = hiddenOk && atObj != null && mH != null && mPackages != null &&
            atmsSingleton != null && sPm != null && clientTxOk
        val summary = "api=${Build.VERSION.SDK_INT} hidden=$hiddenOk at=${atObj != null} " +
            "mH=${mH != null} pkgs=${mPackages != null} atms=${atmsSingleton != null} " +
            "pm=${sPm != null} tx=$clientTxOk"
        return ReadinessProbe(
            ok = allOk,
            hiddenApiOk = hiddenOk,
            activityThreadOk = atObj != null,
            mHOk = mH != null,
            mPackagesOk = mPackages != null,
            atmsOk = atmsSingleton != null,
            pmOk = sPm != null,
            clientTxOk = clientTxOk,
            summary = summary,
        )
    }

    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi")
    @Synchronized
    fun ensureGuestLoaded(
        hostContext: Context,
        vmId: String,
        guestPkg: String,
        guestLabel: String,
        apkPath: String,
        splitPaths: Array<String>,
        libDir: String,
        dataDir: String,
        preferredActivity: String,
        slot: Int,
    ): LoadedGuestApp {
        activeGuest?.let { existing ->
            if (existing.packageName == guestPkg && existing.apkPath == apkPath) {
                VirtualSpaceDebugger.log("LOADER", "Reusing already-loaded guest $guestPkg in :vp$slot", hostContext)
                return existing
            }
        }
        val preload = prepareGuestPreload(
            hostContext = hostContext,
            vmId = vmId,
            guestPkg = guestPkg,
            guestLabel = guestLabel,
            apkPath = apkPath,
            splitPaths = splitPaths,
            libDir = libDir,
            dataDir = dataDir,
            preferredActivity = preferredActivity,
            slot = slot,
        )
        return finalizeGuestOnMainThread(hostContext, preload, slot)
    }

    /**
     * Phase 1 (Background-thread safe):
     * Performs all heavy disk / ZIP / ClassLoader preparation OFF the UI thread so large APKs
     * (100 MB – 2 GB, multi-split games) never freeze the main UI thread or trigger ANRs.
     */
    @Suppress("DEPRECATION")
    fun prepareGuestPreload(
        hostContext: Context,
        vmId: String,
        guestPkg: String,
        guestLabel: String,
        apkPath: String,
        splitPaths: Array<String>,
        libDir: String,
        dataDir: String,
        preferredActivity: String,
        slot: Int,
        overrideProcessName: String? = null,
    ): PreloadedGuest {
        val tStart = System.currentTimeMillis()
        VirtualSpaceDebugger.init(hostContext, currentProcessName.ifBlank { ":vp$slot" })
        unlockHiddenApis()
        activeSlot = slot
        hostPackageName = hostContext.packageName
        hostUid = Process.myUid()
        activeGuestAbiMismatch = ""

        // 1. Enforce Android 14-16 Safer DCL (0444 read-only) on VM base.apk and split APKs
        val vmApkFile = File(apkPath)
        require(vmApkFile.isFile) { "Guest APK not found at $apkPath" }
        ensureReadOnly(vmApkFile)
        val vmValidSplits = splitPaths.map { File(it) }.filter { it.isFile }.onEach { ensureReadOnly(it) }
        val pkgDir = vmApkFile.parentFile ?: File(dataDir)

        // 1b. Dual-Space-grade host /data/app/... APK binding:
        // When a cloned guest app is still installed on the host phone with the EXACT same base.apk size,
        // map its read-only base.apk + split_*.apk directly from /data/app/... (just like Dual Space!)
        // so ART uses host .odex/.vdex AND native libs like libpairipcore.so see genuine /data/app paths
        // — while ALL writable dataDir, /sdcard, and AccountManager stay 100% isolated inside the VM!
        val pm = hostContext.packageManager
        val hostAppInfo = runCatching { pm.getApplicationInfo(guestPkg, 0) }.getOrNull()
        val hostBaseFile = hostAppInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { File(it) }
        val hostSplitFiles = hostAppInfo?.splitSourceDirs?.map { File(it) }.orEmpty()
        val hostApkBound = hostAppInfo != null &&
            hostBaseFile != null &&
            hostBaseFile.isFile &&
            hostBaseFile.canRead() &&
            hostBaseFile.length() == vmApkFile.length() &&
            hostSplitFiles.all { it.isFile && it.canRead() } &&
            (vmValidSplits.isEmpty() || hostSplitFiles.size == vmValidSplits.size)

        val effectiveApkFile = if (hostApkBound) hostBaseFile!! else vmApkFile
        val effectiveApkPath = effectiveApkFile.absolutePath
        val effectiveSplits = if (hostApkBound) hostSplitFiles else vmValidSplits
        val validSplitPaths = effectiveSplits.map { it.absolutePath }.toTypedArray()

        // 2. Ensure isolated guest sandbox directories + VM-scoped AccountManager + native libs
        val dataRoot = File(dataDir).apply { mkdirs() }
        listOf("files", "cache", "code_cache", "databases", "shared_prefs", "no_backup", "app_webview").forEach {
            File(dataRoot, it).mkdirs()
        }
        val vmRootfsDir = if (vmId.isNotBlank()) {
            File(hostContext.filesDir, "vms/$vmId/rootfs")
        } else {
            File(dataDir).parentFile?.parentFile?.parentFile ?: File(hostContext.filesDir, "vms/default/rootfs")
        }
        VirtualAccountManager.initForVm(hostContext, vmId, vmRootfsDir)

        // v33: the account store is per-VM and file-backed, but a GUEST runs in its own :vpN process,
        // where that in-memory list is empty. Linking an account on the phone therefore had no effect
        // on the guest whatsoever — Zombie Catchers sat on its Google screen with accounts=0 even
        // though the phone's account was linked. Re-mirror on every launch so the guest's first query
        // already sees the account the user chose.
        runCatching {
            if (HostAccountBridge.isEnabled(hostContext)) {
                val mirrored = HostAccountBridge.mirrorHostAccounts(hostContext, VirtualAccountManager)
                VirtualSpaceDebugger.log(
                    "ACCOUNT",
                    "host bridge mirror at launch: added=${mirrored.added} already=${mirrored.existed} " +
                        "problem=${mirrored.problem ?: "none"} store=" +
                        VirtualAccountManager.listStoredAccounts("com.google").size,
                    hostContext,
                )
            }
        }

        val nativeDir = File(libDir).apply { mkdirs() }
        val hostAbi = currentProcessAbi()
        val (soCount, apkAbis) = ensureNativeLibsAndScanAbis(hostContext, pkgDir, effectiveApkFile, effectiveSplits, nativeDir, hostAbi)

        // Detect native game / anti-cheat libraries so we hide `su` from PATH automatically for games
        // while keeping full Virtual Root (uid=0 `su`) active for root checkers and utility apps.
        val detectedNativeLibNames = collectNativeLibNames(nativeDir, effectiveApkFile, effectiveSplits, hostAbi)
        val rootStealth = shouldUseRootStealth(detectedNativeLibNames, guestPkg)
        val (vmSdcardDir, vmBinDir) = setupVmIsolatedEnvironment(hostContext, vmId, dataDir, guestPkg, hideRootSu = rootStealth)

        VirtualSpaceDebugger.log(
            "LOADER",
            "Bootstrapping $guestLabel ($guestPkg) base=${effectiveApkFile.length()}B splits=${validSplitPaths.size} libs=$soCount abis=$apkAbis hostApkBound=$hostApkBound rootStealth=$rootStealth sdcard=$vmSdcardDir",
            hostContext,
        )

        // 3. FAST Manifest Parse (NO GET_SIGNING_CERTIFICATES -> avoids hashing 100MB-2GB APK on every launch!)
        val tMan0 = System.currentTimeMillis()
        val fastFlags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_META_DATA or
            PackageManager.GET_PERMISSIONS or
            PackageManager.GET_CONFIGURATIONS
        val pkgInfo = pm.getPackageArchiveInfo(effectiveApkPath, fastFlags)
            ?: pm.getPackageArchiveInfo(
                effectiveApkPath,
                PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS,
            )
            ?: error("Android PackageParser could not parse $effectiveApkPath (corrupt or missing AndroidManifest.xml)")
        val tManMs = System.currentTimeMillis() - tMan0

        val appInfo = pkgInfo.applicationInfo ?: ApplicationInfo()
        val resolvedPkg = pkgInfo.packageName?.takeIf { it.isNotBlank() } ?: guestPkg

        // 3b. O(1) Fast Signature Attachment (< 2 ms via host PM cache or APK Sig Block v2/v3 seek!)
        val tSig0 = System.currentTimeMillis()
        attachSignaturesFast(pm, resolvedPkg, pkgDir, effectiveApkFile, pkgInfo)
        val tSigMs = System.currentTimeMillis() - tSig0

        // 3c. Smart Split-APK Indexing (caches DEX vs native-lib vs resource/asset splits + 1-to-1 splitNames!)
        val splitIndex = ApkFastCache.readOrBuildSplitIndex(pkgDir, effectiveSplits, hostAbi)

        val hostNativeDir = if (hostApkBound) {
            hostAppInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() && File(it).isDirectory }
        } else null
        val effectiveNativeDirPath = hostNativeDir ?: nativeDir.absolutePath

        appInfo.packageName = resolvedPkg
        appInfo.sourceDir = effectiveApkPath
        appInfo.publicSourceDir = effectiveApkPath
        if (validSplitPaths.isNotEmpty()) {
            appInfo.splitSourceDirs = validSplitPaths
            appInfo.splitPublicSourceDirs = validSplitPaths
        }
        // Milestone 19: Detect Android isolatedSplits="true" apps (e.g. Chrome with split_chrome.apk)
        // BEFORE mutating privateFlags/splitDependencies so LoadedApk.SplitDependencyLoaderImpl
        // actually constructs the real child ClassLoader for "chrome" on createContextForSplit("chrome")!
        val rawPrivateFlags = runCatching {
            val fromArchive = (VirtualSpaceReflect.getField(appInfo, "privateFlags") as? Int) ?: 0
            val fromHost = if (hostApkBound && hostAppInfo != null) {
                (VirtualSpaceReflect.getField(hostAppInfo, "privateFlags") as? Int) ?: 0
            } else 0
            fromArchive or fromHost
        }.getOrDefault(0)
        val acfNamePreload = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appInfo.appComponentFactory.orEmpty() else ""
        val isIsolatedSplits = validSplitPaths.isNotEmpty() &&
            splitIndex.dexSplits.isNotEmpty() &&
            usesIsolatedSplits(acfNamePreload, rawPrivateFlags)

        runCatching {
            val pf = (VirtualSpaceReflect.getField(appInfo, "privateFlags") as? Int) ?: 0
            if (isIsolatedSplits) {
                VirtualSpaceReflect.setField(appInfo, "privateFlags", pf or PRIVATE_FLAG_ISOLATED_SPLIT_LOADING)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val hostSplitNames = if (hostApkBound) hostAppInfo?.splitNames else null
                    appInfo.splitNames = when {
                        hostSplitNames != null && hostSplitNames.size == validSplitPaths.size -> hostSplitNames
                        splitIndex.splitNames.size == validSplitPaths.size -> splitIndex.splitNames.toTypedArray()
                        else -> Array(validSplitPaths.size) { idx ->
                            File(validSplitPaths[idx]).nameWithoutExtension.removePrefix("split_")
                        }
                    }
                }
                val hostDeps = if (hostApkBound && hostAppInfo != null) {
                    VirtualSpaceReflect.getField(hostAppInfo, "splitDependencies")
                } else null
                if (hostDeps != null) {
                    VirtualSpaceReflect.setField(appInfo, "splitDependencies", hostDeps)
                } else {
                    val synthDeps = SparseArray<IntArray>(validSplitPaths.size + 1).apply {
                        put(0, intArrayOf(-1))
                        for (i in 1..validSplitPaths.size) put(i, intArrayOf(0))
                    }
                    VirtualSpaceReflect.setField(appInfo, "splitDependencies", synthDeps)
                }
                val hostClNames = if (hostApkBound && hostAppInfo != null) {
                    VirtualSpaceReflect.getField(hostAppInfo, "splitClassLoaderNames") as? Array<*>
                } else null
                val effectiveClNames = if (hostClNames != null && hostClNames.size == validSplitPaths.size) {
                    hostClNames
                } else {
                    arrayOfNulls<String>(validSplitPaths.size)
                }
                VirtualSpaceReflect.setField(appInfo, "splitClassLoaderNames", effectiveClNames)
            } else {
                // Non-isolated multi-split games (e.g. Unity): clear isolatedSplit flag so Android 15/16
                // LoadedApk NEVER invokes SplitDependencyLoaderImpl(null).
                VirtualSpaceReflect.setField(appInfo, "privateFlags", pf and PRIVATE_FLAG_ISOLATED_SPLIT_LOADING.inv())
                VirtualSpaceReflect.setField(appInfo, "splitDependencies", null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val hostSplitNames = if (hostApkBound) hostAppInfo?.splitNames else null
                    appInfo.splitNames = if (hostSplitNames != null && hostSplitNames.size == validSplitPaths.size) {
                        hostSplitNames
                    } else {
                        null
                    }
                }
            }
        }
        appInfo.nativeLibraryDir = effectiveNativeDirPath
        VirtualSpaceReflect.setField(appInfo, "primaryCpuAbi", hostAbi)
        VirtualSpaceReflect.setField(appInfo, "nativeLibraryRootDir", File(effectiveNativeDirPath).parentFile?.absolutePath ?: effectiveNativeDirPath)
        VirtualSpaceReflect.setField(appInfo, "nativeLibraryRootRequiresIsa", true)
        appInfo.dataDir = dataRoot.absolutePath
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appInfo.deviceProtectedDataDir = dataRoot.absolutePath
        }
        VirtualSpaceReflect.setField(appInfo, "credentialProtectedDataDir", dataRoot.absolutePath)
        VirtualSpaceReflect.setField(appInfo, "scanSourceDir", effectiveApkFile.parentFile?.absolutePath ?: effectiveApkPath)
        VirtualSpaceReflect.setField(appInfo, "scanPublicSourceDir", effectiveApkFile.parentFile?.absolutePath ?: effectiveApkPath)
        appInfo.uid = hostUid
        // Authentic guest process name (matching Dual Space / stock Android — NEVER com.paradox.vm:vp*!)
        // In :vc0..:vc7 child processes, overrideProcessName sets ":privileged_process0" / ":sandboxed_process0".
        val guestProcessName = overrideProcessName?.takeIf { it.isNotBlank() }
            ?: appInfo.processName?.takeIf { it.isNotBlank() && !it.startsWith(hostPackageName) }
            ?: resolvedPkg
        appInfo.processName = guestProcessName
        appInfo.enabled = true
        appInfo.flags = appInfo.flags or ApplicationInfo.FLAG_HAS_CODE
        if (appInfo.targetSdkVersion <= 0) appInfo.targetSdkVersion = 34
        pkgInfo.applicationInfo = appInfo

        val actMap = LinkedHashMap<String, ActivityInfo>()
        val svcMap = LinkedHashMap<String, ServiceInfo>()
        val recvMap = LinkedHashMap<String, ActivityInfo>()
        val providers = ArrayList<ProviderInfo>()
        val providerNames = HashSet<String>()

        fun mergeComponentsFrom(sourcePkgInfo: PackageInfo?) {
            if (sourcePkgInfo == null) return
            sourcePkgInfo.activities?.forEach { ai ->
                ai.applicationInfo = appInfo
                ai.packageName = resolvedPkg
                ai.processName = appInfo.processName
                val norm = normalizeComponent(resolvedPkg, ai.name)
                ai.name = norm
                actMap.putIfAbsent(norm, ai)
            }
            sourcePkgInfo.services?.forEach { si ->
                si.applicationInfo = appInfo
                si.packageName = resolvedPkg
                si.processName = appInfo.processName
                val norm = normalizeComponent(resolvedPkg, si.name)
                si.name = norm
                svcMap.putIfAbsent(norm, si)
            }
            sourcePkgInfo.receivers?.forEach { ri ->
                ri.applicationInfo = appInfo
                ri.packageName = resolvedPkg
                ri.processName = appInfo.processName
                val norm = normalizeComponent(resolvedPkg, ri.name)
                ri.name = norm
                recvMap.putIfAbsent(norm, ri)
            }
            sourcePkgInfo.providers?.forEach { pi ->
                pi.applicationInfo = appInfo
                pi.packageName = resolvedPkg
                pi.processName = appInfo.processName
                val norm = normalizeComponent(resolvedPkg, pi.name)
                pi.name = norm
                if (providerNames.add(norm)) providers += pi
            }
        }

        mergeComponentsFrom(pkgInfo)

        // Milestone 17: Play Feature Delivery split APKs (such as Chrome's split_chrome.apk) declare
        // their main browser Activities, Services, and Providers inside DEX split manifests rather
        // than base.apk! Merge them from host PackageInfo (when host-bound) + every DEX split APK.
        if (splitIndex.dexSplits.isNotEmpty() || actMap.size <= 5) {
            if (hostApkBound) {
                runCatching {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(resolvedPkg, fastFlags)
                }.getOrNull()?.let { hostPi ->
                    mergeComponentsFrom(hostPi)
                    if (appInfo.theme == 0 && (hostPi.applicationInfo?.theme ?: 0) != 0) {
                        appInfo.theme = hostPi.applicationInfo!!.theme
                    }
                }
            }
            for (dexSplitPath in splitIndex.dexSplits) {
                runCatching {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(dexSplitPath, fastFlags)
                }.getOrNull()?.let { splitPi ->
                    mergeComponentsFrom(splitPi)
                }
            }
            pkgInfo.activities = actMap.values.toTypedArray()
            pkgInfo.services = svcMap.values.toTypedArray()
            pkgInfo.receivers = recvMap.values.toTypedArray()
            pkgInfo.providers = providers.toTypedArray()
        }

        val launcherAct = resolveLauncherActivity(
            pm = pm,
            pkg = resolvedPkg,
            preferred = preferredActivity,
            activities = actMap,
            baseApkFile = effectiveApkFile,
            dexSplitPaths = splitIndex.dexSplits,
        )
        if (launcherAct !in actMap && launcherAct.isNotBlank()) {
            actMap[launcherAct] = ActivityInfo().apply {
                packageName = resolvedPkg
                name = launcherAct
                applicationInfo = appInfo
                processName = appInfo.processName
                exported = true
                enabled = true
                theme = appInfo.theme
            }
        }
        VirtualSpaceDebugger.log(
            "MANIFEST",
            "pkg=$resolvedPkg proc=$guestProcessName acts=${actMap.size} svcs=${svcMap.size} recvs=${recvMap.size} provs=${providers.size} launcher=$launcherAct theme=0x${Integer.toHexString(appInfo.theme)} (dexSplits=${splitIndex.dexSplits.size}/${validSplitPaths.size})",
            hostContext,
        )

        // 4. Construct isolated PathClassLoader parented directly to BootClassLoader
        // ONLY feed base.apk + actual DEX-containing splits (never 30+ asset-only Unity splits!).
        // Milestone 18-19: For Android isolatedSplits="true" apps (e.g. Chrome with split_chrome.apk
        // and SplitCompatAppComponentFactory), keep ONLY base.apk + sharedJars in the base
        // ClassLoader so LoadedApk.SplitDependencyLoaderImpl loads feature DEX splits into a
        // proper child PathClassLoader (prevents Chrome's ClassLoader mismatch & Preload crashes!).
        val tCl0 = System.currentTimeMillis()

        val sharedJars = discoverSharedFrameworkJars(appInfo)
        if (sharedJars.isNotEmpty()) {
            appInfo.sharedLibraryFiles = sharedJars.toTypedArray()
        }
        // Milestone 22: Match authentic AOSP LoadedApk sharedLibraryLoaders parent-first delegation!
        // Shared framework JARs (especially androidx.window.extensions.jar & androidx.window.sidecar.jar)
        // MUST live in a parent ClassLoader ABOVE base.apk — never appended after base.apk inside the
        // same PathClassLoader! Otherwise R8-shrunk guest APKs like Chrome shadow system interfaces
        // (e.g. androidx.window.extensions.core.util.function.Consumer.accept) and throw NoSuchMethodError!
        val dexPathList = buildGuestApkDexPathList(
            effectiveApkPath = effectiveApkPath,
            dexSplits = splitIndex.dexSplits,
            isIsolatedSplits = isIsolatedSplits,
        )

        // Prioritize genuine APK-direct STORED (uncompressed) native libs (such as Play Store split_config.arm64_v8a.apk)
        // and host nativeLibraryDir BEFORE extracted VM nativeDir — matching Dual Space / stock Android dlopen paths!
        val storedApkLibDirs = buildList {
            for (sp in splitIndex.libSplits) {
                if (hasStoredNativeLibs(File(sp), hostAbi)) add("$sp!/lib/$hostAbi")
            }
            if (hasStoredNativeLibs(effectiveApkFile, hostAbi)) add("$effectiveApkPath!/lib/$hostAbi")
        }
        val libSearchPath = linkedSetOf<String>().apply {
            if (hostNativeDir != null) add(hostNativeDir)
            addAll(storedApkLibDirs)
            add(nativeDir.absolutePath)
            add("$effectiveApkPath!/lib/$hostAbi")
            splitIndex.libSplits.forEach { add("$it!/lib/$hostAbi") }
        }.joinToString(File.pathSeparator)

        val bootClassLoader = ClassLoader.getSystemClassLoader().parent ?: ClassLoader.getSystemClassLoader()
        val sharedLibParent: ClassLoader = if (sharedJars.isNotEmpty()) {
            PathClassLoader(sharedJars.joinToString(File.pathSeparator), bootClassLoader)
        } else {
            bootClassLoader
        }
        val guestClassLoader: ClassLoader = PathClassLoader(dexPathList, libSearchPath, sharedLibParent)
        val tClMs = System.currentTimeMillis() - tCl0
        if (isIsolatedSplits) {
            val sNames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appInfo.splitNames?.joinToString(",").orEmpty() else ""
            val hasDeps = VirtualSpaceReflect.getField(appInfo, "splitDependencies") != null
            VirtualSpaceDebugger.log("LOADER", "Enabled authentic AOSP isolatedSplits mode for $resolvedPkg (base-only CL, ${splitIndex.dexSplits.size} deferred DEX splits, splitDeps=$hasDeps, splitNames=[$sNames])", hostContext)
        }
        if (sharedJars.isNotEmpty()) {
            VirtualSpaceDebugger.log("LOADER", "Attached ${sharedJars.size} shared framework libs in parent ClassLoader: ${sharedJars.joinToString(",") { File(it).name }}", hostContext)
        }

        return PreloadedGuest(
            vmId = vmId,
            resolvedPkg = resolvedPkg,
            guestLabel = guestLabel,
            apkPath = apkPath,
            validSplitPaths = validSplitPaths,
            splitIndex = splitIndex,
            nativeDir = nativeDir,
            dataRoot = dataRoot,
            vmSdcardDir = vmSdcardDir,
            vmBinDir = vmBinDir,
            apkNativeAbis = apkAbis,
            pkgInfo = pkgInfo,
            appInfo = appInfo,
            bootClassLoader = bootClassLoader,
            guestClassLoader = guestClassLoader,
            actMap = actMap,
            svcMap = svcMap,
            recvMap = recvMap,
            providers = providers,
            launcherAct = launcherAct,
            hostApkBound = hostApkBound,
            isIsolatedSplits = isIsolatedSplits,
            tStartMs = tStart,
            tManifestMs = tManMs,
            tSigsMs = tSigMs,
            tClMs = tClMs,
        )
    }

    /**
     * Phase 2 (Main thread):
     * Installs framework hooks, registers LoadedApk + AppComponentFactory + Resources,
     * and initializes guest ContentProviders & Application.onCreate().
     */
    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi")
    @Synchronized
    fun finalizeGuestOnMainThread(
        hostContext: Context,
        preload: PreloadedGuest,
        slot: Int,
        isChildProcess: Boolean = false,
    ): LoadedGuestApp {
        activeGuest?.let { existing ->
            if (existing.packageName == preload.resolvedPkg && existing.apkPath == preload.apkPath) {
                return existing
            }
        }
        val pm = hostContext.packageManager
        val resolvedPkg = preload.resolvedPkg
        val appInfo = preload.appInfo
        val validSplitPaths = preload.validSplitPaths
        val nativeDir = preload.nativeDir
        val dataRoot = preload.dataRoot
        val bootClassLoader = preload.bootClassLoader
        var guestClassLoader = preload.guestClassLoader

        // CRITICAL: Set main thread contextClassLoader so Kotlin Coroutines / ServiceLoader / Compose find guest services!
        Thread.currentThread().contextClassLoader = guestClassLoader

        // 5. Install ALL Android 10-16 Framework Hooks + GMS Main-Looper Shield BEFORE LoadedApk / Application init
        val tHook0 = System.currentTimeMillis()
        VirtualSpaceHooks.installAllHooks(hostContext)
        if (!isChildProcess) {
            VirtualSpaceHooks.installMainLooperGmsShield(hostContext)
        }
        val tHookMs = System.currentTimeMillis() - tHook0

        // 5b. Load guest's binary AXML action/alias/scheme index (base + DEX splits) + initialize VM microG bridge (:vgms)
        val apkFile = File(preload.apkPath)
        val pkgDir = apkFile.parentFile ?: dataRoot
        if (!isChildProcess) {
            val mergedIdx = runCatching {
                ApkIntentFilterParser.readOrBuildMergedIndex(pkgDir, apkFile, preload.splitIndex.dexSplits)
            }.getOrNull()
            activeGuestActionIndex = mergedIdx
            activeGuestAliases.clear()
            mergedIdx?.activityAliases?.forEach { (alias, target) ->
                activeGuestAliases[alias] = target
            }
            preload.actMap.values.forEach { ai ->
                val tgt = ai.targetActivity?.takeIf { it.isNotBlank() }
                if (tgt != null) {
                    activeGuestAliases.putIfAbsent(ai.name, normalizeComponent(resolvedPkg, tgt))
                }
            }
            if (preload.hostApkBound) {
                runCatching {
                    val launchComp = hostContext.packageManager.getLaunchIntentForPackage(resolvedPkg)?.component
                    if (launchComp != null) {
                        val ai = hostContext.packageManager.getActivityInfo(launchComp, 0)
                        val tgt = ai.targetActivity?.takeIf { it.isNotBlank() }
                        if (tgt != null) {
                            activeGuestAliases.putIfAbsent(
                                normalizeComponent(resolvedPkg, launchComp.className),
                                normalizeComponent(resolvedPkg, tgt),
                            )
                        }
                    }
                }
            }
            preloadVmMicroGPackageInfos(hostContext, preload.vmId, resolvedPkg)
            VirtualMicroGClient.initForGuestProcess(hostContext, preload.vmId, resolvedPkg)
        }

        // 6. Create & register real LoadedApk in ActivityThread.mPackages
        localProviders.clear()
        localServices.clear()
        localServiceTokens.clear()
        StubActivityRegistry.resetForNewGuestProcess()
        val acfName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appInfo.appComponentFactory.orEmpty() else ""
        val extractedSoSample = nativeDir.listFiles()?.filter { it.name.endsWith(".so") }
            ?.take(6)?.joinToString(",") { it.name }.orEmpty()
        VirtualSpaceDebugger.log(
            "LOADER",
            "Creating LoadedApk for $resolvedPkg (splits=${validSplitPaths.size}, resSplits=${preload.splitIndex.resSplits.size}, isolatedSplits=${preload.isIsolatedSplits}, child=$isChildProcess, acf=${acfName.ifBlank { "default" }}, hostApkBound=${preload.hostApkBound}, libs=[$extractedSoSample])",
            hostContext,
        )

        val atClass = Class.forName("android.app.ActivityThread")
        val activityThread = VirtualSpaceReflect.invoke(
            null,
            VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"),
        ) ?: error("ActivityThread.currentActivityThread() returned null")

        val compatClass = Class.forName("android.content.res.CompatibilityInfo")
        val defaultCompat = VirtualSpaceReflect.getStaticField(compatClass, "DEFAULT_COMPATIBILITY_INFO")

        @Suppress("UNCHECKED_CAST")
        val mPackages = VirtualSpaceReflect.getField(activityThread, "mPackages") as? MutableMap<String, WeakReference<Any>>
        @Suppress("UNCHECKED_CAST")
        val mResourcePackages = VirtualSpaceReflect.getField(activityThread, "mResourcePackages") as? MutableMap<String, WeakReference<Any>>
        mPackages?.remove(resolvedPkg)
        mResourcePackages?.remove(resolvedPkg)

        val getPkgMethod = VirtualSpaceReflect.findMethod(
            atClass,
            "getPackageInfoNoCheck",
            ApplicationInfo::class.java,
            compatClass,
        ) ?: error("ActivityThread.getPackageInfoNoCheck not found")

        // For non-isolated multi-split games (e.g. 34-split Unity bundles), pass a minimal
        // base-only ApplicationInfo copy so LoadedApk.<init> skips duplicate ClassLoader creation.
        // For authentic Android isolatedSplits="true" apps (e.g. Chrome with split_chrome.apk),
        // preserve split metadata & PRIVATE_FLAG_ISOLATED_SPLIT_LOADING so LoadedApk constructs
        // its real SplitDependencyLoaderImpl (clearing only appComponentFactory until Step 3).
        val baseOnlyAppInfo = ApplicationInfo(appInfo).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appComponentFactory = null
            if (!preload.isIsolatedSplits) {
                splitSourceDirs = null
                splitPublicSourceDirs = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) splitNames = null
                runCatching {
                    val pf = (VirtualSpaceReflect.getField(this, "privateFlags") as? Int) ?: 0
                    VirtualSpaceReflect.setField(this, "privateFlags", pf and PRIVATE_FLAG_ISOLATED_SPLIT_LOADING.inv())
                    VirtualSpaceReflect.setField(this, "splitDependencies", null)
                }
            }
        }

        VirtualSpaceDebugger.log("LOADER/STEP", "1:getPackageInfoNoCheck($resolvedPkg)", hostContext)
        val loadedApk = VirtualSpaceReflect.invoke(activityThread, getPkgMethod, baseOnlyAppInfo, defaultCompat)
            ?: error("getPackageInfoNoCheck returned null for $resolvedPkg")

        VirtualSpaceDebugger.log("LOADER/STEP", "2:patchLoadedApk($resolvedPkg)", hostContext)
        val effectiveSourceDir = appInfo.sourceDir.ifBlank { preload.apkPath }
        VirtualSpaceReflect.setField(loadedApk, "mApplicationInfo", appInfo)
        VirtualSpaceReflect.setField(loadedApk, "mPackageName", resolvedPkg)
        VirtualSpaceReflect.setField(loadedApk, "mAppDir", effectiveSourceDir)
        VirtualSpaceReflect.setField(loadedApk, "mResDir", effectiveSourceDir)
        if (validSplitPaths.isNotEmpty()) {
            // For isolatedSplits apps (Chrome), keep mSplitResDirs 1-to-1 aligned with mSplitAppDirs & mSplitNames!
            val resSplits = if (preload.isIsolatedSplits) {
                validSplitPaths
            } else {
                preload.splitIndex.resSplits.ifEmpty { validSplitPaths.toList() }.toTypedArray()
            }
            VirtualSpaceReflect.setField(loadedApk, "mSplitAppDirs", validSplitPaths)
            VirtualSpaceReflect.setField(loadedApk, "mSplitResDirs", resSplits)
            VirtualSpaceReflect.setField(
                loadedApk,
                "mSplitNames",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appInfo.splitNames else null,
            )
            if (preload.isIsolatedSplits) {
                val clNames = VirtualSpaceReflect.getField(appInfo, "splitClassLoaderNames")
                if (clNames != null) {
                    VirtualSpaceReflect.setField(loadedApk, "mSplitClassLoaderNames", clNames)
                }
                val splitLoaderCls = VirtualSpaceReflect.getField(loadedApk, "mSplitLoader")?.javaClass?.simpleName
                VirtualSpaceDebugger.log("LOADER", "LoadedApk isolatedSplits ready: mSplitLoader=$splitLoaderCls", hostContext)
            }
        }
        VirtualSpaceReflect.setField(loadedApk, "mLibDir", appInfo.nativeLibraryDir.ifBlank { nativeDir.absolutePath })
        VirtualSpaceReflect.setField(loadedApk, "mDataDir", dataRoot.absolutePath)
        VirtualSpaceReflect.setField(loadedApk, "mDataDirFile", dataRoot)
        VirtualSpaceReflect.setField(loadedApk, "mClassLoader", guestClassLoader)
        VirtualSpaceReflect.setField(loadedApk, "mDefaultClassLoader", guestClassLoader)
        VirtualSpaceReflect.setField(loadedApk, "mBaseClassLoader", bootClassLoader)
        VirtualSpaceReflect.setField(loadedApk, "mResources", null)
        VirtualSpaceReflect.setField(loadedApk, "mApplication", null)
        VirtualSpaceReflect.setField(loadedApk, "mSecurityViolation", false)
        VirtualSpaceReflect.setField(loadedApk, "mIncludeCode", true)
        VirtualSpaceReflect.setField(loadedApk, "mRegisterPackage", false)

        // Step 2b: Load compiled guest Resources BEFORE AppComponentFactory.<clinit>() runs so native
        // anti-tamper / PairIP startup code sees valid AssetManager2 resources & assets immediately!
        VirtualSpaceDebugger.log("LOADER/STEP", "2b:getResources($resolvedPkg)", hostContext)
        val tRes0 = System.currentTimeMillis()
        val guestResources = runCatching {
            val mGetRes = VirtualSpaceReflect.findMethodByName(loadedApk.javaClass, "getResources", 0)
            VirtualSpaceReflect.invoke(loadedApk, mGetRes) as? Resources
        }.getOrNull() ?: runCatching {
            // Fallback for massive multi-split games if AssetManager rejected an asset-only split
            if (validSplitPaths.size > 4) {
                VirtualSpaceReflect.setField(loadedApk, "mSplitResDirs", null)
                val mGetRes = VirtualSpaceReflect.findMethodByName(loadedApk.javaClass, "getResources", 0)
                VirtualSpaceReflect.invoke(loadedApk, mGetRes) as? Resources
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            pm.getResourcesForApplication(appInfo)
        }.getOrNull()
        val tResMs = System.currentTimeMillis() - tRes0

        if (guestResources != null) {
            VirtualSpaceReflect.setField(loadedApk, "mResources", guestResources)
            VirtualSpaceDebugger.log("RESOURCES", "Loaded compiled Resources for $resolvedPkg (ok=true, ${tResMs}ms)", hostContext)
        } else {
            VirtualSpaceDebugger.warn("RESOURCES", "Guest Resources returned null for $resolvedPkg!", hostContext)
        }

        // Step 2c: Patch ActivityThread.mBoundApplication + /proc/self/cmdline (Process.setArgV0)
        // BEFORE AppComponentFactory.<clinit>() executes! Matches Dual Space / VirtualApp so
        // ActivityThread.currentPackageName(), currentProcessName(), Application.getProcessName(),
        // mBoundApplication.appInfo.sourceDir, and /proc/self/cmdline ALL match the guest package!
        patchBoundApplicationAndProcessName(hostContext, activityThread, loadedApk, appInfo, resolvedPkg)

        // Register LoadedApk & preliminary activeGuest BEFORE guest AppComponentFactory runs
        // so any PackageManager / ActivityThread lookup inside CoreComponentFactory.<clinit>() succeeds!
        mPackages?.put(resolvedPkg, WeakReference(loadedApk))
        activeGuest = LoadedGuestApp(
            vmId = preload.vmId,
            packageName = resolvedPkg,
            label = preload.guestLabel,
            apkPath = preload.apkPath,
            splitPaths = validSplitPaths,
            libDir = appInfo.nativeLibraryDir.ifBlank { nativeDir.absolutePath },
            dataDir = dataRoot.absolutePath,
            vmSdcardDir = preload.vmSdcardDir,
            vmBinDir = preload.vmBinDir,
            apkNativeAbis = preload.apkNativeAbis,
            packageInfo = preload.pkgInfo,
            applicationInfo = appInfo,
            classLoader = guestClassLoader,
            loadedApk = loadedApk,
            resources = guestResources,
            iconBitmap = null,
            application = null,
            appComponentFactory = null,
            activities = preload.actMap,
            services = preload.svcMap,
            receivers = preload.recvMap,
            providers = preload.providers,
            launcherActivity = preload.launcherAct,
        )

        VirtualSpaceDebugger.log("LOADER/STEP", "3:loadAcf($resolvedPkg)", hostContext)
        var guestAcf: Any? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (acfName.isNotBlank()) {
                runCatching {
                    VirtualSpaceDebugger.log("LOADER/STEP", "3a:loadClass($acfName)", hostContext)
                    val c = guestClassLoader.loadClass(acfName).getDeclaredConstructor().apply { isAccessible = true }
                    VirtualSpaceDebugger.log("LOADER/STEP", "3b:newInstance($acfName)", hostContext)
                    guestAcf = c.newInstance()
                    VirtualSpaceReflect.setField(loadedApk, "mAppComponentFactory", guestAcf)
                    VirtualSpaceDebugger.log("LOADER", "Instantiated guest AppComponentFactory=$acfName", hostContext)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && guestAcf != null) {
                        val mInstCl = VirtualSpaceReflect.findMethod(
                            guestAcf!!.javaClass,
                            "instantiateClassLoader",
                            ClassLoader::class.java,
                            ApplicationInfo::class.java,
                        )
                        if (mInstCl != null) {
                            VirtualSpaceDebugger.log("LOADER/STEP", "3c:instantiateClassLoader($acfName)", hostContext)
                            val customCl = runCatching {
                                VirtualSpaceReflect.invoke(guestAcf, mInstCl, guestClassLoader, appInfo) as? ClassLoader
                            }.onFailure { clErr ->
                                VirtualSpaceDebugger.warn("LOADER", "AppComponentFactory.instantiateClassLoader failed: ${clErr.javaClass.simpleName}: ${clErr.message}", hostContext)
                            }.getOrNull()
                            if (customCl != null) {
                                guestClassLoader = customCl
                                VirtualSpaceReflect.setField(loadedApk, "mClassLoader", guestClassLoader)
                                VirtualSpaceReflect.setField(loadedApk, "mDefaultClassLoader", guestClassLoader)
                                Thread.currentThread().contextClassLoader = guestClassLoader
                                VirtualSpaceDebugger.log("LOADER", "Adopted custom ClassLoader from AppComponentFactory: ${customCl.javaClass.name}", hostContext)
                            }
                        }
                    }
                }.onFailure {
                    VirtualSpaceDebugger.warn("LOADER", "AppComponentFactory $acfName skipped: ${it.javaClass.simpleName}: ${it.message}", hostContext)
                }
            }
            if (guestAcf == null) {
                runCatching {
                    val defaultAcf = Class.forName("android.app.AppComponentFactory").getDeclaredConstructor().newInstance()
                    VirtualSpaceReflect.setField(loadedApk, "mAppComponentFactory", defaultAcf)
                }
            }
        }

        mPackages?.put(resolvedPkg, WeakReference(loadedApk))

        val guestIconBitmap = decodeGuestIconBitmap(guestResources, appInfo)

        val preliminary = LoadedGuestApp(
            vmId = preload.vmId,
            packageName = resolvedPkg,
            label = preload.guestLabel,
            apkPath = preload.apkPath,
            splitPaths = validSplitPaths,
            libDir = appInfo.nativeLibraryDir.ifBlank { nativeDir.absolutePath },
            dataDir = dataRoot.absolutePath,
            vmSdcardDir = preload.vmSdcardDir,
            vmBinDir = preload.vmBinDir,
            apkNativeAbis = preload.apkNativeAbis,
            packageInfo = preload.pkgInfo,
            applicationInfo = appInfo,
            classLoader = guestClassLoader,
            loadedApk = loadedApk,
            resources = guestResources,
            iconBitmap = guestIconBitmap,
            application = null,
            appComponentFactory = guestAcf,
            activities = preload.actMap,
            services = preload.svcMap,
            receivers = preload.recvMap,
            providers = preload.providers,
            launcherActivity = preload.launcherAct,
        )
        activeGuest = preliminary

        // 7. Create & initialize guest Application (+ ContentProviders ONLY in primary process, never child :vc*)
        val instrumentation = VirtualSpaceReflect.getField(activityThread, "mInstrumentation") as? Instrumentation
        val effectiveProviders = if (isChildProcess) emptyList() else preload.providers
        val guestApp = createGuestApplication(hostContext, activityThread, loadedApk, instrumentation, resolvedPkg, effectiveProviders)

        val ready = preliminary.copy(application = guestApp)
        activeGuest = ready
        val totalMs = System.currentTimeMillis() - preload.tStartMs
        VirtualSpaceDebugger.log(
            "LOADER",
            "Guest READY pkg=$resolvedPkg proc=${appInfo.processName} app=${guestApp?.javaClass?.name ?: "null"} child=$isChildProcess [PERF total=${totalMs}ms manifest=${preload.tManifestMs}ms sigs=${preload.tSigsMs}ms cl=${preload.tClMs}ms hooks=${tHookMs}ms res=${tResMs}ms]",
            hostContext,
        )
        return ready
    }

    /**
     * Milestone 19: Bootstraps a guest APK inside an isolated `:vc0..:vc7` child process with
     * an authentic child process name (e.g. `com.android.chrome:privileged_process0` or
     * `com.opera.browser.beta:sandboxed_process0`), skipping ContentProviders & microG init.
     */
    @Synchronized
    fun bootstrapChildGuestForService(
        hostContext: Context,
        vmId: String,
        guestPkg: String,
        guestLabel: String,
        apkPath: String,
        splitPaths: Array<String>,
        libDirPath: String,
        dataDirPath: String,
        childProcessName: String,
        childSlot: Int,
    ): LoadedGuestApp {
        activeGuest?.let { existing ->
            if (existing.packageName == guestPkg && existing.apkPath == apkPath) {
                return existing
            }
        }
        val preload = prepareGuestPreload(
            hostContext = hostContext,
            vmId = vmId,
            guestPkg = guestPkg,
            guestLabel = guestLabel,
            apkPath = apkPath,
            splitPaths = splitPaths,
            libDir = libDirPath,
            dataDir = dataDirPath,
            preferredActivity = "",
            slot = childSlot,
            overrideProcessName = childProcessName,
        )
        return finalizeGuestOnMainThread(hostContext, preload, childSlot, isChildProcess = true)
    }

    /**
     * Milestone 19: Instantiates, attaches, starts (`onCreate`), and binds (`onBind`) a guest
     * child Service (`PrivilegedProcessService*` / `SandboxedProcessService*`) inside `:vc0..:vc7`.
     */
    @SuppressLint("PrivateApi")
    fun createAndBindChildServiceOnMain(
        hostContext: Context,
        guest: LoadedGuestApp,
        className: String,
        targetIntent: Intent,
    ): Pair<Service, IBinder?>? {
        val prevCl = Thread.currentThread().contextClassLoader
        return try {
            Thread.currentThread().contextClassLoader = guest.classLoader
            val svc: Service = run {
                val acf = guest.appComponentFactory
                val viaAcf = if (acf != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val mInst = VirtualSpaceReflect.findMethod(
                        acf.javaClass,
                        "instantiateService",
                        ClassLoader::class.java,
                        String::class.java,
                        Intent::class.java,
                    )
                    runCatching {
                        VirtualSpaceReflect.invoke(acf, mInst, guest.classLoader, className, targetIntent) as? Service
                    }.getOrNull()
                } else null
                viaAcf ?: run {
                    val cls = runCatching { guest.classLoader.loadClass(className) }
                        .recoverCatching {
                            val appCl = guest.application?.classLoader
                            if (appCl != null && appCl !== guest.classLoader) appCl.loadClass(className) else throw it
                        }.getOrThrow()
                    cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as Service
                }
            }

            val atClass = Class.forName("android.app.ActivityThread")
            val activityThread = VirtualSpaceReflect.invoke(
                null,
                VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"),
            )
            val ctxImplCls = Class.forName("android.app.ContextImpl")
            val createAppCtx = VirtualSpaceReflect.findMethod(
                ctxImplCls,
                "createAppContext",
                atClass,
                guest.loadedApk.javaClass,
            )
            val svcCtx = (if (activityThread != null && createAppCtx != null) {
                runCatching { VirtualSpaceReflect.invoke(null, createAppCtx, activityThread, guest.loadedApk) as? Context }.getOrNull()
            } else null) ?: guest.application?.baseContext ?: hostContext
            sanitizeContext(svcCtx, guest.packageName)

            val token = Binder()
            val amProxy = runCatching {
                val amCls = Class.forName("android.app.ActivityManager")
                VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(amCls, "getService"))
            }.getOrNull()

            val attachMethod = Service::class.java.declaredMethods.firstOrNull {
                it.name == "attach" && it.parameterTypes.size == 6
            }?.apply { isAccessible = true }
            if (attachMethod != null && activityThread != null) {
                attachMethod.invoke(svc, svcCtx, activityThread, className, token, guest.application, amProxy)
            } else {
                val attachBase = VirtualSpaceReflect.findMethod(ContextWrapper::class.java, "attachBaseContext", Context::class.java)
                VirtualSpaceReflect.invoke(svc, attachBase, svcCtx)
            }

            svc.onCreate()
            val binder = svc.onBind(targetIntent)
            svc to binder
        } catch (t: Throwable) {
            val root = VirtualSpaceDebugger.rootCause(t)
            VirtualSpaceDebugger.warn("VCHILD", "createAndBindChildService($className) failed: ${root.javaClass.simpleName}: ${root.message}", hostContext)
            null
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }
    }

    /**
     * Populates pkgInfo.signatures & pkgInfo.signingInfo in < 2 ms without hashing the APK body:
     *  Tier 1: Copy directly from host PackageManagerService cache if this package is installed on host.
     *  Tier 2: Read cached or O(1)-extracted X.509 DER certs from APK Signing Block v2/v3 via ApkFastCache.
     */
    @Suppress("DEPRECATION")
    private fun attachSignaturesFast(
        pm: PackageManager,
        resolvedPkg: String,
        pkgDir: File,
        apkFile: File,
        pkgInfo: PackageInfo,
    ) {
        // Tier 0: microG explicit `fake-signature` metadata spoofing when running microG GMS / Companion
        val fakeSigHex = pkgInfo.applicationInfo?.metaData?.getString("fake-signature")
        if (!fakeSigHex.isNullOrBlank() &&
            (resolvedPkg == VirtualMicroGClient.PKG_GMS || resolvedPkg == VirtualMicroGClient.PKG_VENDING)
        ) {
            val fakeBytes = hexToBytesOrNull(fakeSigHex)
            if (fakeBytes != null && fakeBytes.isNotEmpty()) {
                applyDerSignatures(pkgInfo, listOf(fakeBytes))
                return
            }
        }

        // Tier 1: Instant IPC from host PM if this app was cloned from host (< 1 ms, 0 disk I/O)
        val hostFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val hostPkg = runCatching { pm.getPackageInfo(resolvedPkg, hostFlags) }.getOrNull()
        if (hostPkg != null) {
            if (hostPkg.signatures?.isNotEmpty() == true) {
                pkgInfo.signatures = hostPkg.signatures
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hostPkg.signingInfo != null) {
                pkgInfo.signingInfo = hostPkg.signingInfo
            }
            if (pkgInfo.signatures?.isNotEmpty() == true) return
        }

        // Tier 2: O(1) seek to APK Sig Block v2/v3 + disk cache (< 2 ms even on 1 GB APKs!)
        val derCerts = ApkFastCache.readOrBuildSigCache(pkgDir, apkFile)
        if (derCerts.isNotEmpty()) {
            applyDerSignatures(pkgInfo, derCerts)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyDerSignatures(pkgInfo: PackageInfo, derCerts: List<ByteArray>) {
        val sigs = derCerts.map { Signature(it) }.toTypedArray()
        pkgInfo.signatures = sigs
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val detailsCls = VirtualSpaceReflect.findClass("android.content.pm.PackageParser\$SigningDetails")
                    ?: VirtualSpaceReflect.findClass("android.content.pm.SigningDetails")
                if (detailsCls != null) {
                    val ctor = detailsCls.declaredConstructors.firstOrNull {
                        val pt = it.parameterTypes
                        pt.size >= 2 && pt[0] == Array<Signature>::class.java && pt[1] == Int::class.javaPrimitiveType
                    }?.apply { isAccessible = true }
                    val details = when (ctor?.parameterTypes?.size) {
                        2 -> ctor.newInstance(sigs, 2)
                        3 -> ctor.newInstance(sigs, 2, null)
                        4 -> ctor.newInstance(sigs, 2, null, null)
                        else -> null
                    }
                    if (details != null) {
                        val siCtor = SigningInfo::class.java.getDeclaredConstructor(detailsCls).apply { isAccessible = true }
                        pkgInfo.signingInfo = siCtor.newInstance(details)
                    }
                }
            }
        }
    }

    internal fun hexToBytesOrNull(hex: String): ByteArray? {
        val clean = hex.trim().replace(":", "").replace(" ", "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    /**
     * Verifies extracted native .so libraries, extracts any missing primary-ABI .so files on demand,
     * and detects 32-bit-only (armeabi-v7a) APKs running inside a 64-bit (arm64-v8a) VM process.
     */
    private fun ensureNativeLibsAndScanAbis(
        hostContext: Context,
        pkgDir: File,
        baseApk: File,
        splits: List<File>,
        nativeDir: File,
        hostAbi: String,
    ): Pair<Int, List<String>> {
        val existingCount = nativeDir.listFiles()?.count { it.name.endsWith(".so") } ?: 0
        if (existingCount > 0) {
            return existingCount to listOf(hostAbi)
        }
        val abiMarker = File(pkgDir, "abi_scan.v1")
        val fingerprint = "$hostAbi:${baseApk.length()}:${splits.size}"
        if (abiMarker.isFile) {
            val lines = runCatching { abiMarker.readLines() }.getOrDefault(emptyList())
            if (lines.firstOrNull() == fingerprint) {
                val cachedAbis = lines.getOrNull(1)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
                recordAbiMismatchIfNeeded(hostContext, hostAbi, 0, cachedAbis)
                return 0 to cachedAbis
            }
        }

        val foundAbis = linkedSetOf<String>()
        var extracted = 0
        val allApks = buildList { add(baseApk); addAll(splits) }
        val targetPrefix = "lib/$hostAbi/"
        val fallbackPrefix = when {
            hostAbi.startsWith("arm64") -> "lib/arm64-v8a/"
            hostAbi == "armeabi-v7a" -> "lib/armeabi/"
            else -> targetPrefix
        }

        for (apk in allApks) {
            runCatching {
                ZipFile(apk).use { zf ->
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val ze = en.nextElement()
                        if (!ze.name.startsWith("lib/") || !ze.name.endsWith(".so")) continue
                        val parts = ze.name.split('/')
                        if (parts.size >= 3) foundAbis += parts[1]
                        if (ze.name.startsWith(targetPrefix) || ze.name.startsWith(fallbackPrefix)) {
                            val outSo = File(nativeDir, ze.name.substringAfterLast('/'))
                            zf.getInputStream(ze).use { inp ->
                                outSo.outputStream().use { out -> inp.copyTo(out) }
                            }
                            outSo.setReadable(true, false)
                            outSo.setExecutable(true, false)
                            extracted++
                        }
                    }
                }
            }
        }

        val abiList = foundAbis.toList()
        runCatching { abiMarker.writeText("$fingerprint\n${abiList.joinToString(",")}\n") }
        recordAbiMismatchIfNeeded(hostContext, hostAbi, extracted, abiList)
        return extracted to abiList
    }

    private fun recordAbiMismatchIfNeeded(
        hostContext: Context,
        hostAbi: String,
        extractedCount: Int,
        apkAbis: List<String>,
    ) {
        val is64Host = hostAbi.contains("64")
        val has64InApk = apkAbis.any { it.contains("64") }
        val has32InApk = apkAbis.any { !it.contains("64") }
        if (is64Host && extractedCount == 0 && apkAbis.isNotEmpty() && !has64InApk) {
            val msg = "32-bit-only APK (native ABIs=${apkAbis.joinToString(",")}) cannot load inside 64-bit ($hostAbi) Virtual Space. Install Paradox VM 32-bit (paradox-vm-arm32-release.apk) side-by-side to run 32-bit apps natively!"
            activeGuestAbiMismatch = msg
            VirtualSpaceDebugger.warn("ABI", msg, hostContext)
        } else if (!is64Host && extractedCount == 0 && apkAbis.isNotEmpty() && !has32InApk) {
            val msg = "64-bit-only APK (native ABIs=${apkAbis.joinToString(",")}) cannot load inside 32-bit ($hostAbi) Virtual Space. Launch this app in main 64-bit Paradox VM."
            activeGuestAbiMismatch = msg
            VirtualSpaceDebugger.warn("ABI", msg, hostContext)
        }
    }

    @SuppressLint("PrivateApi")
    private fun createGuestApplication(
        hostContext: Context,
        activityThread: Any,
        loadedApk: Any,
        instrumentation: Instrumentation?,
        guestPkg: String,
        providers: List<ProviderInfo>,
    ): Application? {
        return runCatching {
            // Reset Android's process-global NetworkSecurityConfig ApplicationConfig BEFORE makeApplicationInner
            // so guest apps with custom per-domain XML (like microG Services) never throw
            // "RuntimeException: Found multiple conflicting per-domain rules" against host's cleartext default!
            runCatching {
                val appCfgCls = Class.forName("android.security.net.config.ApplicationConfig")
                val setDef = VirtualSpaceReflect.findMethod(appCfgCls, "setDefaultInstance", appCfgCls)
                VirtualSpaceReflect.invoke(null, setDef, null)
            }
            // Milestone 39: Pre-load natives BEFORE makeApplicationInner. MT Manager / PairIP /
            // obfuscated AppComponentFactory static inits need JNI symbols available at
            // Class.newInstance time — loading after makeApplication is already too late.
            preloadGuestNativeLibs(guestPkg, loadedApk, hostContext)

            val makeApp = VirtualSpaceReflect.findMethod(
                loadedApk.javaClass,
                "makeApplicationInner",
                Boolean::class.javaPrimitiveType!!,
                Instrumentation::class.java,
            ) ?: VirtualSpaceReflect.findMethod(
                loadedApk.javaClass,
                "makeApplication",
                Boolean::class.javaPrimitiveType!!,
                Instrumentation::class.java,
            )
            val app = VirtualSpaceReflect.invoke(loadedApk, makeApp, false, null) as? Application
            if (app != null) {
                sanitizeContext(app.baseContext, guestPkg)
                VirtualSpaceReflect.setField(activityThread, "mInitialApplication", app)
                installGuestProvidersSafely(hostContext, app, providers, guestPkg)

                ParadoxNativeIo.refresh()
                VirtualSpaceDebugger.log("APP", "Calling ${app.javaClass.name}.onCreate()", hostContext)
                if (instrumentation != null) {
                    instrumentation.callApplicationOnCreate(app)
                } else {
                    app.onCreate()
                }
                ParadoxNativeIo.refresh()
                VirtualSpaceDebugger.log("APP", "${app.javaClass.name}.onCreate() completed OK", hostContext)
            }
            app
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("APP", "Application init failed for $guestPkg: ${err.javaClass.simpleName}: ${err.message}", hostContext)
            VirtualSpaceDebugger.recordCrash(hostContext, guestPkg, guestPkg, "Application.onCreate", err)
        }.getOrNull()
    }

    /**
     * Milestone 43: find and load critical native libs for MT Manager etc.
     *
     * m42 found critical=0 because SELinux often blocks listing
     * /data/app/<other-pkg>/lib/arm64. The VM-extracted copy under
     * files/vms/.../rootfs/data/app/<pkg>/lib/arm64 is readable and
     * already populated by ensureNativeLibsAndScanAbis.
     *
     * Strategy:
     *  1. Collect every candidate dir (mLibDir, host nativeLibraryDir, VM rootfs lib dir)
     *  2. Prefer VM rootfs paths (always readable)
     *  3. For known critical names, open by absolute path even if listFiles fails
     *  4. Copy to private dir, Runtime.load0(guestCL, privatePath)
     */
    @SuppressLint("PrivateApi")
    private fun preloadGuestNativeLibs(guestPkg: String, loadedApk: Any, hostContext: Context) {
        runCatching {
            val guestCl = (VirtualSpaceReflect.getField(loadedApk, "mClassLoader") as? ClassLoader)
                ?: Thread.currentThread().contextClassLoader
                ?: return@runCatching

            val criticalNames = listOf(
                "libmt1.so", "libmt2.so", "libmt3.so", "libmtprotect.so",
                "libhook.so", "liblsplant.so", "libffmpegJNI.so", "libffmpeg.so",
            )
            val hardSkip = setOf(
                "libpairipcore.so", "libquack.so", "libyoga.so", "libfbjni.so",
                "libmain.so", "libtt_ugen_layout.so",
            )

            val searchDirs = linkedSetOf<File>()
            // 1) LoadedApk.mLibDir
            (VirtualSpaceReflect.getField(loadedApk, "mLibDir") as? String)
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it) }
                ?.takeIf { it.isDirectory }
                ?.let { searchDirs += it }
            // 2) Host package nativeLibraryDir
            runCatching {
                hostContext.packageManager.getApplicationInfo(guestPkg, 0).nativeLibraryDir
                    ?.takeIf { it.isNotBlank() }
                    ?.let { File(it) }
                    ?.takeIf { it.isDirectory }
                    ?.let { searchDirs += it }
            }
            // 3) activeGuest.libDir
            activeGuest?.libDir?.takeIf { it.isNotBlank() }?.let { File(it).takeIf { f -> f.isDirectory } }
                ?.let { searchDirs += it }
            // 4) VM rootfs extracted lib dirs (always under our filesDir - SELinux OK)
            val vmRoot = File(hostContext.filesDir, "vms")
            if (vmRoot.isDirectory) {
                vmRoot.listFiles()?.forEach { vmDir ->
                    val candidates = listOf(
                        File(vmDir, "rootfs/data/app/$guestPkg/lib/arm64"),
                        File(vmDir, "rootfs/data/app/$guestPkg/lib/arm64-v8a"),
                        File(vmDir, "rootfs/data/app/$guestPkg/lib"),
                    )
                    candidates.filter { it.isDirectory }.forEach { searchDirs += it }
                }
            }

            // Resolve each critical name by probing dirs (works even when listFiles is blocked)
            val resolved = linkedMapOf<String, File>()
            for (name in criticalNames) {
                for (dir in searchDirs) {
                    val f = File(dir, name)
                    if (f.isFile && f.canRead() && f.length() > 0L) {
                        resolved[name] = f
                        break
                    }
                }
            }
            // Also pick up any other .so we can list (non-critical, non-skip) from readable dirs
            for (dir in searchDirs) {
                runCatching {
                    dir.listFiles()?.filter { it.isFile && it.extension == "so" }?.forEach { f ->
                        if (f.name !in hardSkip && f.name !in resolved) {
                            // only add extras that look like mt/hook family
                            val n = f.name.lowercase()
                            if (n.startsWith("libmt") || n.contains("hook") || n.contains("lsplant") || n.contains("ffmpeg")) {
                                resolved[f.name] = f
                            }
                        }
                    }
                }
            }

            VirtualSpaceDebugger.log(
                "NATIVE_PRELOAD",
                "m43: search dirs=${searchDirs.size} resolved=${resolved.size} names=${resolved.keys} for $guestPkg",
                hostContext,
            )

            if (resolved.isEmpty()) {
                ensureGuestNativeLibraryPath(
                    guestCl, guestPkg,
                    searchDirs.map { it.absolutePath },
                    hostContext,
                )
                return@runCatching
            }

            val vmId = activeGuest?.vmId?.takeIf { it.isNotBlank() } ?: "vm_main"
            val privateDir = File(hostContext.filesDir, "vms/$vmId/native_preload/$guestPkg").apply { mkdirs() }

            val load0 = runCatching {
                Runtime::class.java.getDeclaredMethod(
                    "load0",
                    ClassLoader::class.java,
                    String::class.java,
                ).also { it.isAccessible = true }
            }.getOrNull()

            if (load0 == null) {
                // Without Runtime.load0 there is no way to bind a private path to the guest
                // loader, and silently reporting "failed" hides that fact.
                VirtualSpaceDebugger.warn(
                    "NATIVE_PRELOAD",
                    "m46: Runtime.load0 unavailable on this ART — cannot preload " +
                        "${resolved.size} libs for $guestPkg; guest System.loadLibrary() will " +
                        "resolve only through nativeLibraryDirectories",
                    hostContext,
                )
            }

            var loaded = 0
            var failed = 0
            val failures = ArrayList<String>()
            // m46: phase ordering is load-bearing, not cosmetic — see GuestNativePreloadPolicy.
            // Plain tool libs must land first so an AppComponentFactory's own System.loadLibrary()
            // succeeds; packer protectors go last because they assert on the process shape and
            // can SIGKILL the guest, which would erase the reasons the earlier loads failed.
            val ordered = GuestNativePreloadPolicy.orderForLoad(resolved.keys)
                .mapNotNull { name -> resolved[name]?.let { name to it } }
            for ((name, soFile) in ordered) {
                val dest = File(privateDir, name)
                val copied = runCatching {
                    if (!dest.exists() || dest.length() != soFile.length()) {
                        soFile.copyTo(dest, overwrite = true)
                    }
                    true
                }.getOrDefault(false)
                if (!copied) {
                    failed++
                    failures += "$name from ${soFile.absolutePath}: copy into $privateDir failed"
                    VirtualSpaceDebugger.warn("NATIVE_PRELOAD", "m43: copy failed $name from ${soFile.absolutePath}", hostContext)
                    continue
                }
                if (GuestNativePreloadPolicy.shouldDefer(name)) {
                    // Still exposed on the search path (ensureGuestNativeLibraryPath below) so the
                    // guest loads it itself, on its own schedule, instead of us pre-empting it.
                    VirtualSpaceDebugger.log(
                        "NATIVE_PRELOAD",
                        "m46: deferring $name (packer protector: self-kills on process-shape mismatch; " +
                            "left for the guest to load so other failures stay observable)",
                        hostContext,
                    )
                    continue
                }
                if (load0 == null) {
                    failed++
                    failures += "$name: Runtime.load0 unavailable"
                    continue
                }
                var loadError: Throwable? = null
                val ok = runCatching {
                    load0.invoke(Runtime.getRuntime(), guestCl, dest.absolutePath)
                    true
                }.onFailure { err -> loadError = err }.getOrDefault(false)
                if (ok) {
                    loaded++
                    VirtualSpaceDebugger.log(
                        "NATIVE_PRELOAD",
                        "m46: load0 OK $name under guestCL (phase=${GuestNativePreloadPolicy.phaseOf(name)}, from ${soFile.parent})",
                        hostContext,
                    )
                } else {
                    failed++
                    // m46: the dynamic linker's own message is the only thing that explains WHY.
                    val reason = GuestNativePreloadPolicy.describeLoadFailure(name, soFile.absolutePath, loadError)
                    failures += reason
                    VirtualSpaceDebugger.warn("NATIVE_PRELOAD", "m46: load0 FAILED $reason", hostContext)
                }
            }

            ensureGuestNativeLibraryPath(
                guestCl, guestPkg,
                searchDirs.map { it.absolutePath } + listOf(privateDir.absolutePath),
                hostContext,
            )

            VirtualSpaceDebugger.log(
                "NATIVE_PRELOAD",
                "m43: critical preload for $guestPkg loaded=$loaded failed=$failed resolved=${resolved.size}" +
                    if (ordered.any { GuestNativePreloadPolicy.shouldDefer(it.first) }) " (protectors deferred)" else "",
                hostContext,
            )
            if (failed > 0) {
                // One consolidated line so a reader never has to grep eight separate warnings, and
                // never has to guess whether the guest's later UnsatisfiedLinkError came from here.
                VirtualSpaceDebugger.warn(
                    "NATIVE_PRELOAD",
                    "m46: preload failures for $guestPkg (every .so on disk was found, none bound): " +
                        failures.joinToString(" | ") +
                        " — a guest JNI class will now throw UnsatisfiedLinkError / NoClassDefFoundError",
                    hostContext,
                )
            }
        }.onFailure { err ->
            VirtualSpaceDebugger.warn(
                "NATIVE_PRELOAD",
                "m43: preload crashed for $guestPkg: ${err.javaClass.simpleName}: ${err.message}",
                hostContext,
            )
        }
    }

    /**
     * Ensure guest ClassLoader.nativeLibraryDirectories includes host/VM lib dirs.
     */
    @SuppressLint("PrivateApi")
    private fun ensureGuestNativeLibraryPath(
        guestCl: ClassLoader,
        guestPkg: String,
        extraDirs: List<String>,
        hostContext: Context,
    ) {
        runCatching {
            val dirs = linkedSetOf<String>()
            dirs.addAll(extraDirs.filter { it.isNotBlank() })
            runCatching {
                hostContext.packageManager.getApplicationInfo(guestPkg, 0).nativeLibraryDir
                    ?.takeIf { it.isNotBlank() }
                    ?.let { dirs += it }
            }
            if (dirs.isEmpty()) return@runCatching

            val pathList = VirtualSpaceReflect.getField(guestCl, "pathList") ?: return@runCatching
            @Suppress("UNCHECKED_CAST")
            val existing = (VirtualSpaceReflect.getField(pathList, "nativeLibraryDirectories") as? List<*>)
                ?.mapNotNull { (it as? File)?.absolutePath ?: it as? String }
                ?.toMutableList()
                ?: mutableListOf()
            var changed = false
            for (d in dirs) {
                if (existing.none { it == d }) {
                    existing.add(0, d)
                    changed = true
                }
            }
            if (!changed) {
                VirtualSpaceDebugger.log(
                    "NATIVE_PRELOAD",
                    "m43: guest CL native paths already OK for $guestPkg (${existing.size} entries)",
                    hostContext,
                )
                return@runCatching
            }
            val fileList = existing.map { File(it) }
            VirtualSpaceReflect.setField(pathList, "nativeLibraryDirectories", ArrayList(fileList))
            runCatching {
                val makeElements = pathList.javaClass.declaredMethods.firstOrNull { m ->
                    m.name.contains("makePathElements", ignoreCase = true) && m.parameterTypes.size in 1..3
                }?.also { it.isAccessible = true }
                if (makeElements != null) {
                    val elements = when (makeElements.parameterTypes.size) {
                        1 -> makeElements.invoke(null, fileList)
                        2 -> makeElements.invoke(null, fileList, null)
                        else -> makeElements.invoke(null, fileList, null, null)
                    }
                    VirtualSpaceReflect.setField(pathList, "nativeLibraryPathElements", elements)
                }
            }
            VirtualSpaceDebugger.log(
                "NATIVE_PRELOAD",
                "m43: patched guest CL nativeLibraryDirectories for $guestPkg: $dirs",
                hostContext,
            )
        }.onFailure { err ->
            VirtualSpaceDebugger.warn(
                "NATIVE_PRELOAD",
                "m43: ensureGuestNativeLibraryPath failed: ${err.javaClass.simpleName}: ${err.message}",
                hostContext,
            )
        }
    }

    private fun installGuestProvidersSafely(hostContext: Context, app: Application, providers: List<ProviderInfo>, guestPkg: String) {
        if (providers.isEmpty()) return
        val cl = activeGuest?.classLoader ?: return
        var okCount = 0
        var registeredAuths = 0
        for (pi in providers) {
            if (pi.name.isNullOrBlank()) continue
            runCatching {
                val entry = instantiateAndRegisterProvider(cl, app, pi)
                if (entry != null) {
                    okCount++
                    registeredAuths += pi.authority.orEmpty().split(';').count { it.isNotBlank() }
                }
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("PROVIDERS", "Skipped ${pi.name}: ${err.javaClass.simpleName}: ${err.message}", hostContext)
            }
        }
        VirtualSpaceDebugger.log(
            "PROVIDERS",
            "Initialized $okCount/${providers.size} ContentProviders ($registeredAuths authorities routed in-process) for $guestPkg",
            hostContext,
        )
    }

    private fun instantiateAndRegisterProvider(
        cl: ClassLoader,
        appContext: Context,
        pi: ProviderInfo,
    ): LocalProviderEntry? {
        val cls = cl.loadClass(pi.name)
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val cp = ctor.newInstance() as? ContentProvider ?: return null
        // Clear custom signature/manifest permission gates for in-process guest-to-guest queries
        // (provider is never published to host AMS, only reachable inside this isolated :vpX process).
        // Preserve original `exported` flag: androidx.core.content.FileProvider.attachInfo() explicitly
        // throws SecurityException("Provider must not be exported") if exported == true!
        val localInfo = ProviderInfo(pi).apply {
            readPermission = null
            writePermission = null
            pathPermissions = null
            exported = pi.exported
        }
        val attach = VirtualSpaceReflect.findMethod(
            ContentProvider::class.java,
            "attachInfo",
            Context::class.java,
            ProviderInfo::class.java,
        )
        VirtualSpaceReflect.invoke(cp, attach, appContext, localInfo)
        val getIcp = VirtualSpaceReflect.findMethodByName(ContentProvider::class.java, "getIContentProvider", 0)
        val iProvider = VirtualSpaceReflect.invoke(cp, getIcp)
        val entry = if (iProvider != null) LocalProviderEntry(localInfo, cp, iProvider) else null
        if (entry != null && !localInfo.authority.isNullOrBlank()) {
            localInfo.authority.split(';').map { it.trim() }.filter { it.isNotBlank() }.forEach { auth ->
                localProviders[auth] = entry
            }
        }
        return entry
    }

    /**
     * Resolves an in-process guest ContentProvider by authority (stripping any leading `<userId>@`).
     * Supports lazy on-demand instantiation if the authority belongs to the active guest's manifest.
     */
    fun findLocalProvider(authority: String?): LocalProviderEntry? {
        val clean = authority?.substringAfter('@')?.trim().orEmpty()
        if (clean.isEmpty()) return null
        localProviders[clean]?.let { return it }

        // Check activeGuest and all companionPackages (inside :vgms)
        val candidates = buildList {
            activeGuest?.let { add(it) }
            companionPackages.values.forEach { if (it.packageName != activeGuest?.packageName) add(it) }
        }
        for (g in candidates) {
            val pi = g.providers.firstOrNull { p ->
                p.authority.orEmpty().split(';').any { it.trim() == clean }
            } ?: continue
            val appCtx: Context = g.application ?: continue
            return runCatching { instantiateAndRegisterProvider(g.classLoader, appCtx, pi) }.getOrNull()
        }
        return null
    }

    fun findLocalProviderInfo(authority: String?): ProviderInfo? {
        val clean = authority?.substringAfter('@')?.trim().orEmpty()
        if (clean.isEmpty()) return null
        localProviders[clean]?.let { return it.info }
        activeGuest?.providers?.firstOrNull { pi ->
            pi.authority.orEmpty().split(';').any { it.trim() == clean }
        }?.let { return it }
        for (g in companionPackages.values) {
            g.providers.firstOrNull { pi ->
                pi.authority.orEmpty().split(';').any { it.trim() == clean }
            }?.let { return it }
        }
        return null
    }

    fun sanitizeContext(ctx: Context?, guestPkg: String) {
        var cur: Context? = ctx
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.javaClass.name == "android.app.ContextImpl") {
                VirtualSpaceReflect.setField(cur, "mBasePackageName", guestPkg)
                VirtualSpaceReflect.setField(cur, "mOpPackageName", hostPackageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        val attr = VirtualSpaceReflect.getField(cur, "mAttributionSource")
                        if (attr != null) {
                            sanitizeAttributionSource(attr)
                        }
                    }
                }
                // Fix Android 14-16 SettingsProvider / ContentResolver UID check:
                // ApplicationContentResolver caches mPackageName separately from ContextImpl.mOpPackageName!
                runCatching {
                    val cr = VirtualSpaceReflect.getField(cur, "mContentResolver")
                    if (cr != null) {
                        VirtualSpaceReflect.setField(cr, "mPackageName", hostPackageName)
                    }
                }
                // Bind external files/cache/obb dirs directly into VM isolated /sdcard
                val vmSdcard = activeVmSdcardDir
                if (vmSdcard.isNotBlank()) {
                    runCatching {
                        val extFiles = File(vmSdcard, "Android/data/$guestPkg/files").apply { mkdirs() }
                        val extCache = File(vmSdcard, "Android/data/$guestPkg/cache").apply { mkdirs() }
                        val extObb = File(vmSdcard, "Android/obb/$guestPkg").apply { mkdirs() }
                        VirtualSpaceReflect.setField(cur, "mExternalFilesDirs", arrayOf(extFiles))
                        VirtualSpaceReflect.setField(cur, "mExternalCacheDirs", arrayOf(extCache))
                        VirtualSpaceReflect.setField(cur, "mObbDirs", arrayOf(extObb))
                    }
                }
                runCatching {
                    val pmObj = VirtualSpaceReflect.getField(cur, "mPackageManager")
                    val hookedPm = VirtualSpaceHooks.proxiedPackageManager
                    if (pmObj != null && hookedPm != null) {
                        VirtualSpaceReflect.setField(pmObj, "mPM", hookedPm)
                    }
                }
                VirtualAccountManager.patchAccountManagerOnContext(cur)
                break
            }
            cur = if (cur is ContextWrapper) cur.baseContext else null
            depth++
        }
    }

    private fun collectNativeLibNames(
        nativeDir: File,
        baseApk: File,
        splits: List<File>,
        hostAbi: String,
    ): Set<String> {
        val names = LinkedHashSet<String>()
        nativeDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".so")) names += f.name
        }
        if (names.isEmpty()) {
            val targetPrefix = "lib/$hostAbi/"
            val all = buildList { add(baseApk); addAll(splits) }
            for (apk in all) {
                runCatching {
                    ZipFile(apk).use { zf ->
                        val en = zf.entries()
                        while (en.hasMoreElements()) {
                            val name = en.nextElement().name
                            if (name.startsWith(targetPrefix) && name.endsWith(".so")) {
                                names += name.substringAfterLast('/')
                            }
                        }
                    }
                }
            }
        }
        return names
    }

    private fun hasStoredNativeLibs(apkFile: File, hostAbi: String): Boolean {
        if (!apkFile.isFile) return false
        val prefix = "lib/$hostAbi/"
        return runCatching {
            ZipFile(apkFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val ze = en.nextElement()
                    if (ze.name.startsWith(prefix) && ze.name.endsWith(".so")) {
                        return@use ze.method == ZipEntry.STORED
                    }
                }
                false
            }
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun patchBoundApplicationAndProcessName(
        hostContext: Context,
        activityThread: Any,
        loadedApk: Any,
        appInfo: ApplicationInfo,
        resolvedPkg: String,
    ) {
        val targetProcName = appInfo.processName?.takeIf { it.isNotBlank() } ?: resolvedPkg
        val boundApp = VirtualSpaceReflect.getField(activityThread, "mBoundApplication")
        if (boundApp != null) {
            VirtualSpaceReflect.setField(boundApp, "appInfo", appInfo)
            VirtualSpaceReflect.setField(boundApp, "processName", targetProcName)
            VirtualSpaceReflect.setField(boundApp, "info", loadedApk)
        }
        val argV0Ok = runCatching {
            val mSetArgV0 = VirtualSpaceReflect.findMethod(Process::class.java, "setArgV0", String::class.java)
            if (mSetArgV0 != null) {
                VirtualSpaceReflect.invoke(null, mSetArgV0, targetProcName)
                true
            } else false
        }.getOrDefault(false)
        VirtualSpaceDebugger.log(
            "IDENTITY",
            "Bound guest identity pkg=$resolvedPkg proc=$targetProcName boundApp=${boundApp != null} setArgV0=$argV0Ok",
            hostContext,
        )
    }

    // -------------------------------------------------------------------------
    // Multi-Package Companion Loader (:vgms microG Services + microG Companion)
    // -------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi")
    fun loadCompanionGuestPackage(
        hostContext: Context,
        vmId: String,
        guestPkg: String,
        pkgDir: File,
        baseApk: File,
        dataDir: File,
        actionIndex: ApkIntentFilterParser.ComponentActionIndex,
    ): LoadedGuestApp? {
        companionPackages[guestPkg]?.let { return it }
        if (!baseApk.isFile) return null
        ensureReadOnly(baseApk)
        dataDir.mkdirs()
        val nativeDir = File(pkgDir, currentProcessLibSubdir()).apply { mkdirs() }
        val splits = pkgDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
            ?.sortedBy { it.name }
            ?.onEach { ensureReadOnly(it) }
            .orEmpty()
        val validSplitPaths = splits.map { it.absolutePath }.toTypedArray()

        val pm = hostContext.packageManager
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_META_DATA or
            PackageManager.GET_PERMISSIONS
        val pkgInfo = pm.getPackageArchiveInfo(baseApk.absolutePath, flags) ?: return null
        val appInfo = pkgInfo.applicationInfo ?: return null
        pkgInfo.packageName = guestPkg
        appInfo.packageName = guestPkg
        appInfo.sourceDir = baseApk.absolutePath
        appInfo.publicSourceDir = baseApk.absolutePath
        if (validSplitPaths.isNotEmpty()) {
            appInfo.splitSourceDirs = validSplitPaths
            appInfo.splitPublicSourceDirs = validSplitPaths
        }
        appInfo.dataDir = dataDir.absolutePath
        appInfo.nativeLibraryDir = nativeDir.absolutePath
        appInfo.uid = hostUid
        appInfo.processName = guestPkg
        appInfo.flags = appInfo.flags or ApplicationInfo.FLAG_HAS_CODE or ApplicationInfo.FLAG_SYSTEM
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appInfo.deviceProtectedDataDir = File(dataDir, "device_protected").apply { mkdirs() }.absolutePath
            VirtualSpaceReflect.setField(appInfo, "credentialProtectedDataDir", dataDir.absolutePath)
        }

        val hostAbi = currentProcessAbi()
        ensureNativeLibsAndScanAbis(hostContext, pkgDir, baseApk, splits, nativeDir, hostAbi)
        attachSignaturesFast(pm, guestPkg, pkgDir, baseApk, pkgInfo)

        val sharedJars = discoverSharedFrameworkJars(appInfo)
        if (sharedJars.isNotEmpty()) {
            appInfo.sharedLibraryFiles = sharedJars.toTypedArray()
        }
        val dexElements = buildGuestApkDexPathList(
            effectiveApkPath = baseApk.absolutePath,
            dexSplits = validSplitPaths.toList(),
            isIsolatedSplits = false,
        )

        val bootCl = ClassLoader.getSystemClassLoader().parent ?: ClassLoader.getSystemClassLoader()
        val sharedParentCl: ClassLoader = if (sharedJars.isNotEmpty()) {
            PathClassLoader(sharedJars.joinToString(File.pathSeparator), bootCl)
        } else {
            bootCl
        }
        val cl = PathClassLoader(dexElements, nativeDir.absolutePath, sharedParentCl)

        val actMap = LinkedHashMap<String, ActivityInfo>()
        pkgInfo.activities?.forEach { ai ->
            ai.applicationInfo = appInfo
            ai.packageName = guestPkg
            ai.name = normalizeComponent(guestPkg, ai.name)
            actMap[ai.name] = ai
        }
        val svcMap = LinkedHashMap<String, ServiceInfo>()
        pkgInfo.services?.forEach { si ->
            si.applicationInfo = appInfo
            si.packageName = guestPkg
            si.name = normalizeComponent(guestPkg, si.name)
            svcMap[si.name] = si
        }
        val recvMap = LinkedHashMap<String, ActivityInfo>()
        pkgInfo.receivers?.forEach { ri ->
            ri.applicationInfo = appInfo
            ri.packageName = guestPkg
            ri.name = normalizeComponent(guestPkg, ri.name)
            recvMap[ri.name] = ri
        }
        val providers = pkgInfo.providers?.map { pi ->
            pi.applicationInfo = appInfo
            pi.packageName = guestPkg
            pi.name = normalizeComponent(guestPkg, pi.name)
            pi
        }.orEmpty()

        val atClass = Class.forName("android.app.ActivityThread")
        val activityThread = VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"))
            ?: return null
        val compatClass = Class.forName("android.content.res.CompatibilityInfo")
        val defaultCompat = VirtualSpaceReflect.getStaticField(compatClass, "DEFAULT_COMPATIBILITY_INFO")
        val getPkgMethod = VirtualSpaceReflect.findMethod(atClass, "getPackageInfoNoCheck", ApplicationInfo::class.java, compatClass)
            ?: return null
        val baseOnlyAppInfo = ApplicationInfo(appInfo).apply {
            splitSourceDirs = null
            splitPublicSourceDirs = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) splitNames = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appComponentFactory = null
        }
        val loadedApk = VirtualSpaceReflect.invoke(activityThread, getPkgMethod, baseOnlyAppInfo, defaultCompat)
            ?: return null
        VirtualSpaceReflect.setField(loadedApk, "mApplicationInfo", appInfo)
        VirtualSpaceReflect.setField(loadedApk, "mPackageName", guestPkg)
        VirtualSpaceReflect.setField(loadedApk, "mAppDir", baseApk.absolutePath)
        VirtualSpaceReflect.setField(loadedApk, "mResDir", baseApk.absolutePath)
        VirtualSpaceReflect.setField(loadedApk, "mLibDir", nativeDir.absolutePath)
        VirtualSpaceReflect.setField(loadedApk, "mDataDir", dataDir.absolutePath)
        VirtualSpaceReflect.setField(loadedApk, "mDataDirFile", dataDir)
        VirtualSpaceReflect.setField(loadedApk, "mClassLoader", cl)
        VirtualSpaceReflect.setField(loadedApk, "mDefaultClassLoader", cl)
        VirtualSpaceReflect.setField(loadedApk, "mBaseClassLoader", bootCl)
        VirtualSpaceReflect.setField(loadedApk, "mResources", null)
        VirtualSpaceReflect.setField(loadedApk, "mApplication", null)
        VirtualSpaceReflect.setField(loadedApk, "mSecurityViolation", false)
        VirtualSpaceReflect.setField(loadedApk, "mIncludeCode", true)
        VirtualSpaceReflect.setField(loadedApk, "mRegisterPackage", false)

        val guestRes = runCatching {
            val mGetRes = VirtualSpaceReflect.findMethodByName(loadedApk.javaClass, "getResources", 0)
            VirtualSpaceReflect.invoke(loadedApk, mGetRes) as? Resources
        }.getOrNull() ?: runCatching { pm.getResourcesForApplication(appInfo) }.getOrNull()
        if (guestRes != null) VirtualSpaceReflect.setField(loadedApk, "mResources", guestRes)

        @Suppress("UNCHECKED_CAST")
        val mPackages = VirtualSpaceReflect.getField(activityThread, "mPackages") as? MutableMap<String, WeakReference<Any>>
        mPackages?.put(guestPkg, WeakReference(loadedApk))

        val prelim = LoadedGuestApp(
            vmId = vmId,
            packageName = guestPkg,
            label = guestPkg,
            apkPath = baseApk.absolutePath,
            splitPaths = validSplitPaths,
            libDir = nativeDir.absolutePath,
            dataDir = dataDir.absolutePath,
            vmSdcardDir = activeVmSdcardDir,
            vmBinDir = activeVmBinDir,
            packageInfo = pkgInfo,
            applicationInfo = appInfo,
            classLoader = cl,
            loadedApk = loadedApk,
            resources = guestRes,
            iconBitmap = null,
            application = null,
            appComponentFactory = null,
            activities = actMap,
            services = svcMap,
            receivers = recvMap,
            providers = providers,
            launcherActivity = "",
        )
        companionPackages[guestPkg] = prelim
        if (activeGuest == null) activeGuest = prelim

        val prevCl = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = cl
        val app = try {
            runCatching {
                val appCfgCls = Class.forName("android.security.net.config.ApplicationConfig")
                val setDef = VirtualSpaceReflect.findMethod(appCfgCls, "setDefaultInstance", appCfgCls)
                VirtualSpaceReflect.invoke(null, setDef, null)
            }
            val makeApp = VirtualSpaceReflect.findMethod(
                loadedApk.javaClass,
                "makeApplicationInner",
                Boolean::class.javaPrimitiveType!!,
                Instrumentation::class.java,
            ) ?: VirtualSpaceReflect.findMethod(
                loadedApk.javaClass,
                "makeApplication",
                Boolean::class.javaPrimitiveType!!,
                Instrumentation::class.java,
            )
            val createdApp = VirtualSpaceReflect.invoke(loadedApk, makeApp, false, null) as? Application
            if (createdApp != null) {
                sanitizeContext(createdApp.baseContext, guestPkg)
                // Register all ContentProviders using this companion's own ClassLoader & Application context!
                var provOk = 0
                for (pi in providers) {
                    if (pi.name.isNullOrBlank()) continue
                    runCatching {
                        if (instantiateAndRegisterProvider(cl, createdApp, pi) != null) provOk++
                    }.onFailure { err ->
                        VirtualSpaceDebugger.warn("VGMS_PROV", "Skipped ${pi.name}: ${err.message}", hostContext)
                    }
                }
                VirtualSpaceDebugger.log("VGMS_PROV", "Registered $provOk/${providers.size} providers for $guestPkg", hostContext)
                runCatching { createdApp.onCreate() }.onFailure { err ->
                    VirtualSpaceDebugger.warn("VGMS_APP", "$guestPkg Application.onCreate warning: ${err.message}", hostContext)
                }
            }
            createdApp
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }

        val ready = prelim.copy(application = app)
        companionPackages[guestPkg] = ready
        if (activeGuest?.packageName == guestPkg) activeGuest = ready
        return ready
    }

    /**
     * Registers authentic `PackageInfo` + X.509 signatures of a calling guest APK inside `:vgms`
     * so microG Companion's `LicensingService` and microG Services' `PackageUtils.checkPackageUid`
     * verify the calling guest package's versionCode and signatures accurately.
     */
    @Suppress("DEPRECATION")
    fun registerCallerPackageInfo(
        hostContext: Context,
        vmId: String,
        callerPkg: String,
        callerApkPath: String,
    ) {
        if (callerPkg.isBlank() || externalPackageInfos.containsKey(callerPkg)) return
        if (companionPackages.containsKey(callerPkg)) return
        val apkFile = when {
            callerApkPath.isNotBlank() && File(callerApkPath).isFile -> File(callerApkPath)
            else -> File(hostContext.filesDir, "vms/${vmId.ifBlank { "default" }}/rootfs/data/app/$callerPkg/base.apk")
        }
        if (!apkFile.isFile) return
        runCatching {
            val pm = hostContext.packageManager
            val pi = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_META_DATA) ?: return@runCatching
            pi.packageName = callerPkg
            pi.applicationInfo?.let { ai ->
                ai.packageName = callerPkg
                ai.sourceDir = apkFile.absolutePath
                ai.publicSourceDir = apkFile.absolutePath
                ai.uid = hostUid
            }
            attachSignaturesFast(pm, callerPkg, apkFile.parentFile ?: apkFile, apkFile, pi)
            externalPackageInfos[callerPkg] = pi
            VirtualSpaceDebugger.log(
                "VGMS_PM",
                "Registered caller $callerPkg (v=${pi.versionCode}, sigs=${pi.signatures?.size ?: 0}) in :vgms PM",
                hostContext,
            )
        }
    }

    /**
     * Preloads lightweight `PackageInfo` metadata (with spoofed Google signatures) for VM-installed
     * `microG Services` & `microG Companion` inside `:vpX` guest processes so `GoogleApiAvailability`
     * and Play Store checks see the VM's microG rather than host GMS!
     */
    @Suppress("DEPRECATION")
    /** Milestone 27: guest-facing GMS version reported to guests (see [preloadVmMicroGPackageInfos]). */
    const val VM_SPOOFED_GMS_VERSION_CODE = 254700000
    const val VM_SPOOFED_GMS_VERSION_NAME = "25.47.00 (270000-000000)"

    private fun preloadVmMicroGPackageInfos(hostContext: Context, vmId: String, activePkg: String) {
        val appDir = File(hostContext.filesDir, "vms/${vmId.ifBlank { "default" }}/rootfs/data/app")
        val pm = hostContext.packageManager
        for (pkg in listOf(VirtualMicroGClient.PKG_GMS, VirtualMicroGClient.PKG_VENDING)) {
            if (pkg == activePkg || externalPackageInfos.containsKey(pkg)) continue
            val pkgDir = File(appDir, pkg)
            val baseApk = File(pkgDir, "base.apk")
            if (!baseApk.isFile) continue
            runCatching {
                val pi = pm.getPackageArchiveInfo(baseApk.absolutePath, PackageManager.GET_META_DATA) ?: return@runCatching
                pi.packageName = pkg
                pi.applicationInfo?.let { ai ->
                    ai.packageName = pkg
                    ai.sourceDir = baseApk.absolutePath
                    ai.publicSourceDir = baseApk.absolutePath
                    ai.uid = hostUid
                }
                attachSignaturesFast(pm, pkg, pkgDir, baseApk, pi)
                if (pkg == VirtualMicroGClient.PKG_GMS) {
                    // Milestone 27/28/32: guests' GoogleApiAvailability compares the reported GMS
                    // versionCode against the MIN_APK_VERSION baked into their play-services-basement;
                    // microG's own (much lower) versionCode made Modern Ops post "Update Google Play
                    // services to use Modern Ops" and could block game loading. Report a modern GMS
                    // version in the GUEST-FACING mirror only — microG's own identity is untouched!
                    pi.versionCode = VM_SPOOFED_GMS_VERSION_CODE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        // longVersionCode only exists on API 28+; a NoSuchFieldError here would abort
                        // the whole preload runCatching on API 26-27 devices!
                        pi.longVersionCode = VM_SPOOFED_GMS_VERSION_CODE.toLong()
                    }
                    pi.versionName = VM_SPOOFED_GMS_VERSION_NAME
                    val sigCount = pi.signatures?.size ?: 0
                    val hasSigningInfo = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pi.signingInfo != null
                    VirtualSpaceDebugger.log(
                        "GMS_SPOOF",
                        "GMS_SPOOF version=$VM_SPOOFED_GMS_VERSION_CODE name=$VM_SPOOFED_GMS_VERSION_NAME sigs=$sigCount signingInfo=$hasSigningInfo (guest-facing only)",
                        hostContext,
                    )
                }
                externalPackageInfos[pkg] = pi
                if (pkg == VirtualMicroGClient.PKG_GMS) {
                    // microG Services also provides GSF (`com.google.android.gsf`)
                    val gsfPi = PackageInfo().apply {
                        packageName = VirtualMicroGClient.PKG_GSF
                        versionCode = pi.versionCode
                        versionName = pi.versionName
                        applicationInfo = pi.applicationInfo
                        signatures = pi.signatures
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) signingInfo = pi.signingInfo
                    }
                    externalPackageInfos[VirtualMicroGClient.PKG_GSF] = gsfPi
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // In-Process Guest Service & BroadcastReceiver Engine
    // -------------------------------------------------------------------------

    fun resolveServiceInGuest(intent: Intent?): ServiceInfo? {
        if (intent == null) return null
        // Inside :vgms multi-package host, resolve across all loaded microG packages first
        companionServiceResolver?.invoke(intent)?.let { return it.second }
        val guest = activeGuest ?: return null
        val comp = intent.component
        if (comp != null) {
            val norm = normalizeComponent(guest.packageName, comp.className)
            if (comp.packageName == guest.packageName || norm in guest.services) {
                return guest.services[norm] ?: ServiceInfo().apply {
                    packageName = guest.packageName
                    name = norm
                    applicationInfo = guest.applicationInfo
                    processName = guest.applicationInfo.processName
                    exported = true
                    enabled = true
                }
            }
            return null
        }
        val act = intent.action.orEmpty()
        val pkg = intent.`package`.orEmpty()
        // Exact binary AXML <intent-filter><action> lookup when targeting the active guest
        if ((pkg.isBlank() || pkg == guest.packageName) && act.isNotBlank()) {
            val mapped = activeGuestActionIndex?.resolveServiceClass(act)
            if (!mapped.isNullOrBlank() && mapped in guest.services) {
                return guest.services[mapped]
            }
        }
        if (guest.packageName == "com.google.android.gms") {
            val microGTarget = when {
                act.contains("checkin", ignoreCase = true) -> "org.microg.gms.checkin.CheckinService"
                act.contains("gcm", ignoreCase = true) || act.contains("c2dm", ignoreCase = true) ->
                    "org.microg.gms.gcm.McsService"
                else -> null
            }
            if (microGTarget != null && microGTarget in guest.services) {
                return guest.services[microGTarget]
            }
        }
        if (pkg == guest.packageName && act.isNotBlank()) {
            // Best-effort match by simple name or action suffix
            val hint = act.substringAfterLast('.')
            guest.services.values.firstOrNull { it.name.endsWith(".$hint", ignoreCase = true) }?.let { return it }
        }
        return null
    }

    fun isLocalServiceToken(token: Any?): Boolean = token is IBinder && localServiceTokens.containsKey(token)

    @SuppressLint("PrivateApi")
    private fun getOrCreateLocalServiceOnMain(
        hostContext: Context,
        guest: LoadedGuestApp,
        className: String,
    ): LocalServiceEntry? {
        localServices[className]?.let { return it }
        return runCatching {
            val cls = guest.classLoader.loadClass(className)
            val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
            val svc = ctor.newInstance() as? Service ?: return null

            val atClass = Class.forName("android.app.ActivityThread")
            val activityThread = VirtualSpaceReflect.invoke(
                null,
                VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"),
            )
            val ctxImplCls = Class.forName("android.app.ContextImpl")
            val createAppCtx = VirtualSpaceReflect.findMethod(
                ctxImplCls,
                "createAppContext",
                atClass,
                guest.loadedApk.javaClass,
            )
            val svcCtx = (if (activityThread != null && createAppCtx != null) {
                runCatching { VirtualSpaceReflect.invoke(null, createAppCtx, activityThread, guest.loadedApk) as? Context }.getOrNull()
            } else null) ?: guest.application?.baseContext ?: hostContext
            sanitizeContext(svcCtx, guest.packageName)

            val token = Binder()
            val amProxy = runCatching {
                val amCls = Class.forName("android.app.ActivityManager")
                val mGetSvc = VirtualSpaceReflect.findMethod(amCls, "getService")
                VirtualSpaceReflect.invoke(null, mGetSvc)
            }.getOrNull()

            val attachMethod = Service::class.java.declaredMethods.firstOrNull {
                it.name == "attach" && it.parameterTypes.size == 6
            }?.apply { isAccessible = true }
            if (attachMethod != null && activityThread != null) {
                attachMethod.invoke(svc, svcCtx, activityThread, className, token, guest.application, amProxy)
            } else {
                val attachBase = VirtualSpaceReflect.findMethod(ContextWrapper::class.java, "attachBaseContext", Context::class.java)
                VirtualSpaceReflect.invoke(svc, attachBase, svcCtx)
                VirtualSpaceReflect.setField(svc, "mThread", activityThread)
                VirtualSpaceReflect.setField(svc, "mClassName", className)
                VirtualSpaceReflect.setField(svc, "mToken", token)
                VirtualSpaceReflect.setField(svc, "mApplication", guest.application)
                VirtualSpaceReflect.setField(svc, "mActivityManager", amProxy)
            }

            val entry = LocalServiceEntry(className = className, token = token, service = svc)
            localServices[className] = entry
            localServiceTokens[token] = className
            svc.onCreate()
            VirtualSpaceDebugger.log("SERVICE", "Created in-process guest Service: $className", hostContext)
            entry
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("SERVICE", "Failed to create guest Service $className: ${err.javaClass.simpleName}: ${err.message}", hostContext)
        }.getOrNull()
    }

    fun startLocalService(hostContext: Context, intent: Intent, si: ServiceInfo): ComponentName {
        val compStarter = companionServiceStarter
        if (compStarter != null && companionPackages.containsKey(si.packageName)) {
            return compStarter.invoke(intent, si)
        }
        val guest = activeGuest ?: return ComponentName(si.packageName, si.name)
        val comp = ComponentName(si.packageName, si.name)
        val startId = serviceStartIdSeq.getAndIncrement()
        val intentCopy = Intent(intent).apply {
            component = comp
            setExtrasClassLoader(guest.classLoader)
        }
        mainHandler.post {
            runCatching {
                val entry = getOrCreateLocalServiceOnMain(hostContext, guest, si.name) ?: return@post
                entry.service.onStartCommand(intentCopy, 0, startId)
                VirtualSpaceDebugger.log("SERVICE", "Dispatched onStartCommand(${si.name}, startId=$startId)", hostContext)
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("SERVICE", "onStartCommand(${si.name}) error: ${err.javaClass.simpleName}: ${err.message}", hostContext)
            }
        }
        return comp
    }

    fun bindLocalService(hostContext: Context, intent: Intent, si: ServiceInfo, serviceConn: Any?): Int {
        val compBinder = companionServiceBinder
        if (compBinder != null && companionPackages.containsKey(si.packageName)) {
            return compBinder.invoke(intent, si, serviceConn)
        }
        val guest = activeGuest ?: return 0
        val comp = ComponentName(si.packageName, si.name)
        val intentCopy = Intent(intent).apply {
            component = comp
            setExtrasClassLoader(guest.classLoader)
        }
        mainHandler.post {
            runCatching {
                val entry = getOrCreateLocalServiceOnMain(hostContext, guest, si.name) ?: return@post
                val rawBinder = entry.service.onBind(intentCopy)
                val deliveredBinder = if (rawBinder != null) {
                    wrapBinderIfGmsBroker(hostContext, rawBinder, si.name)
                } else {
                    null
                }
                if (serviceConn != null) {
                    entry.boundIntents[serviceConn] = comp to intentCopy
                    if (deliveredBinder != null) {
                        val m3 = VirtualSpaceReflect.findMethod(
                            serviceConn.javaClass,
                            "connected",
                            ComponentName::class.java,
                            IBinder::class.java,
                            Boolean::class.javaPrimitiveType!!,
                        )
                        if (m3 != null) {
                            VirtualSpaceReflect.invoke(serviceConn, m3, comp, deliveredBinder, false)
                        } else {
                            val m2 = VirtualSpaceReflect.findMethod(
                                serviceConn.javaClass,
                                "connected",
                                ComponentName::class.java,
                                IBinder::class.java,
                            )
                            VirtualSpaceReflect.invoke(serviceConn, m2, comp, deliveredBinder)
                        }
                    }
                }
                VirtualSpaceDebugger.log(
                    "SERVICE",
                    "Bound in-process guest Service: ${si.name} (binder=${rawBinder != null}, asyncBroker=${deliveredBinder is AsyncGmsBrokerBinder})",
                    hostContext,
                )
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("SERVICE", "bindLocalService(${si.name}) error: ${err.javaClass.simpleName}: ${err.message}", hostContext)
            }
        }
        return 1
    }

    fun unbindLocalService(hostContext: Context, serviceConn: Any?): Boolean {
        if (serviceConn == null) return false
        val matched = localServices.values.firstOrNull { it.boundIntents.containsKey(serviceConn) } ?: return false
        mainHandler.post {
            runCatching {
                val pair = matched.boundIntents.remove(serviceConn)
                if (pair != null && matched.boundIntents.isEmpty()) {
                    matched.service.onUnbind(pair.second)
                }
            }
        }
        return true
    }

    fun stopLocalService(hostContext: Context, className: String): Boolean {
        val entry = localServices.remove(className) ?: return false
        localServiceTokens.remove(entry.token)
        mainHandler.post {
            runCatching {
                entry.service.onDestroy()
                VirtualSpaceDebugger.log("SERVICE", "Destroyed in-process guest Service: $className", hostContext)
            }
        }
        return true
    }

    fun stopLocalServiceByToken(hostContext: Context, token: Any?): Boolean {
        if (token !is IBinder) return false
        val clsName = localServiceTokens.remove(token) ?: return false
        return stopLocalService(hostContext, clsName)
    }

    fun dispatchLocalBroadcast(hostContext: Context, intent: Intent): Boolean {
        val guest = activeGuest ?: return false
        val comp = intent.component
        val targetNames = LinkedHashSet<String>()
        if (comp != null) {
            val norm = normalizeComponent(guest.packageName, comp.className)
            if (comp.packageName == guest.packageName || norm in guest.receivers) {
                targetNames += norm
            }
        } else {
            val act = intent.action.orEmpty()
            if (guest.packageName == "com.google.android.gms" &&
                (act.startsWith("org.microg.gms.checkin.") || act.contains("CHECKIN", ignoreCase = true))
            ) {
                guest.receivers.keys.firstOrNull { it.endsWith("checkin.TriggerReceiver") }?.let { targetNames += it }
            }
        }
        if (targetNames.isEmpty()) return false

        val intentCopy = Intent(intent).apply { setExtrasClassLoader(guest.classLoader) }
        val appCtx: Context = guest.application ?: hostContext
        mainHandler.post {
            for (clsName in targetNames) {
                runCatching {
                    val cls = guest.classLoader.loadClass(clsName)
                    val recv = cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as? BroadcastReceiver
                        ?: return@runCatching
                    recv.onReceive(appCtx, intentCopy)
                    VirtualSpaceDebugger.log("BROADCAST", "Dispatched in-process guest BroadcastReceiver: $clsName (act=${intentCopy.action})", hostContext)
                }.onFailure { err ->
                    VirtualSpaceDebugger.warn("BROADCAST", "Receiver $clsName error: ${err.javaClass.simpleName}: ${err.message}", hostContext)
                }
            }
        }
        return true
    }

    internal fun sanitizeAttributionSource(attr: Any?) {
        var cur: Any? = attr
        var guard = 0
        while (guard++ < 6) {
            val node = cur ?: break
            var next: Any? = null
            val ok = runCatching {
                val state = VirtualSpaceReflect.getField(node, "mAttributionSourceState")
                if (state != null) {
                    VirtualSpaceReflect.setField(state, "packageName", hostPackageName)
                    VirtualSpaceReflect.setField(state, "uid", hostUid)
                }
                next = VirtualSpaceReflect.getField(node, "mNext")
            }.isSuccess
            if (!ok) return
            cur = next
        }
    }

    /**
     * Provisions the VM instance's isolated virtual /sdcard and virtual-root /bin/su environment:
     *  - <vmRootfs>/sdcard/{Download,Documents,DCIM,Pictures,Music,Android/data/<pkg>/...}
     *  - <vmRootfs>/bin/{su,sudo,id,whoami} -> symlinks to <nativeLibraryDir>/libparadox_su.so
     *  - Sets PATH, PARADOX_VM_SDCARD, PARADOX_VM_BIN, EXTERNAL_STORAGE, HOME via Os.setenv
     */
    private fun setupVmIsolatedEnvironment(
        hostContext: Context,
        vmId: String,
        dataDir: String,
        guestPkg: String,
        hideRootSu: Boolean = false,
    ): Pair<String, String> {
        val vmRootfs = if (vmId.isNotBlank()) {
            File(hostContext.filesDir, "vms/$vmId/rootfs")
        } else {
            // dataDir is typically .../vms/<id>/rootfs/data/data/<pkg>
            File(dataDir).parentFile?.parentFile?.parentFile ?: File(hostContext.filesDir, "vms/default/rootfs")
        }
        val sdcard = File(vmRootfs, "sdcard").apply { mkdirs() }
        listOf(
            "Download",
            "Documents",
            "DCIM",
            "Pictures",
            "Music",
            "Movies",
            "Android/data/$guestPkg/files",
            "Android/data/$guestPkg/cache",
            "Android/obb/$guestPkg",
        ).forEach { File(sdcard, it).mkdirs() }

        val readme = File(sdcard, "Paradox_VM_Storage_Info.txt")
        if (!readme.exists()) {
            runCatching {
                readme.writeText(
                    "Paradox VM Isolated Virtual Storage (VM: ${vmId.ifBlank { "default" }})\n" +
                        "Apps inside this VM read and write here instead of your host phone storage.\n" +
                        "Paradox-SU provides a virtual root *inside* this folder: a rootless " +
                        "multi-call binary that reports uid=0 to apps in this rootfs. It needs no " +
                        "device root and no VM boot. Apps detected as games/anti-cheat do not get " +
                        "it on PATH.\n",
                )
            }
        }

        val vmBin = File(vmRootfs, "bin").apply { mkdirs() }
        val suBin = File(hostContext.applicationInfo.nativeLibraryDir, "libparadox_su.so")
        if (suBin.isFile) {
            // v2.15: link su into every bin dir a guest may search, not just <rootfs>/bin. The old code
            // only populated <rootfs>/bin, so a guest whose PATH is /system/bin:/system/xbin (the
            // default on every Android) found NOTHING — which is exactly "root isn't applying on the
            // APKs". Now the same multi-call binary answers as su/sudo/id/whoami wherever they look.
            val binDirs = listOf(
                vmBin,
                File(vmRootfs, "system/bin"),
                File(vmRootfs, "system/xbin"),
                File(vmRootfs, "sbin"),
            )
            for (dir in binDirs) {
                dir.mkdirs()
                listOf("su", "sudo", "whoami").forEach { linkName ->
                    val dst = File(dir, linkName)
                    runCatching {
                        runCatching { Os.remove(dst.absolutePath) }
                        Os.symlink(suBin.absolutePath, dst.absolutePath)
                    }.onFailure { err ->
                        // symlink refused (some volumes) -> copy the binary instead
                        runCatching {
                            suBin.copyTo(dst, overwrite = true)
                            dst.setExecutable(true, false)
                        }.onFailure {
                            VirtualSpaceDebugger.warn("VROOT", "su link/copy $linkName failed: ${err.message}", hostContext)
                        }
                    }
                }
                // 'id' must NOT shadow the guest's own id binary if one exists; only add it where empty.
                val idDst = File(dir, "id")
                if (!idDst.exists()) {
                    runCatching {
                        Os.symlink(suBin.absolutePath, idDst.absolutePath)
                    }.onFailure {
                        runCatching { suBin.copyTo(idDst, overwrite = true); idDst.setExecutable(true, false) }
                    }
                }
            }
            VirtualSpaceDebugger.log(
                "VROOT",
                "paradox_su linked into " + binDirs.joinToString(", ") { it.name } +
                    " (guest PATH will find su without the engine being booted)",
                hostContext,
            )
        } else {
            VirtualSpaceDebugger.warn("VROOT", "libparadox_su.so not found in ${hostContext.applicationInfo.nativeLibraryDir}", hostContext)
        }

        activeVmSdcardDir = sdcard.absolutePath
        activeVmBinDir = vmBin.absolutePath

        // Milestone 24: Install ELF GOT/PLT Native I/O Path Virtualizer (libparadox_io.so) for
        // non-anti-cheat apps so guest apps see clean `/storage/emulated/0` across Java & native
        // APIs while 100% of filesystem reads/writes stay isolated inside `<vmRootfs>/sdcard`.
        // Skipped when hideRootSu == true (anti-cheat / PairIP / Unity games) to keep memory spotless.
        val nativeIoActive = if (!hideRootSu) {
            ParadoxNativeIo.install(sdcard.absolutePath)
        } else {
            false
        }
        val exposedExternalStorage = if (nativeIoActive) "/storage/emulated/0" else sdcard.absolutePath

        runCatching {
            Os.setenv("PARADOX_VM_ROOTFS", vmRootfs.absolutePath, true)
            Os.setenv("PARADOX_VM_SDCARD", sdcard.absolutePath, true)
            Os.setenv("EXTERNAL_STORAGE", exposedExternalStorage, true)
            Os.setenv("HOME", exposedExternalStorage, true)
            val curPath = Os.getenv("PATH").orEmpty()
            if (hideRootSu) {
                // Root Stealth for Unity/PairIP/anti-cheat games: strip VM `su` dir from PATH
                val cleaned = curPath.split(':').filter { it.isNotBlank() && it != vmBin.absolutePath }
                    .joinToString(":").ifBlank { "/system/bin:/system/xbin:/product/bin:/vendor/bin" }
                Os.setenv("PATH", cleaned, true)
                // m47: this used to read "VirtualRoot=stealth", which users reasonably read as "root is on".
                // Say what it actually is: Paradox-SU is a rootless multi-call binary that reports
                // uid=0 to anything inside this rootfs. It needs NO device root and NO VM boot, and
                // for a game/anti-cheat guest it is deliberately removed from PATH so the guest
                // cannot see it. Nothing here touches the host phone.
                VirtualSpaceDebugger.log(
                    "VROOT",
                    "VM Storage=${sdcard.absolutePath} | VirtualRoot=stealth " +
                        "(rootless Paradox-SU, reports uid=0 inside this rootfs only — no device root " +
                        "and no VM boot required; su/$vmBin.name removed from PATH and native I/O " +
                        "virtualisation skipped because $guestPkg ships anti-cheat/PairIP natives)",
                    hostContext,
                )
            } else {
                Os.setenv("PARADOX_VM_BIN", vmBin.absolutePath, true)
                val newPath = when {
                    curPath.isBlank() -> "${vmBin.absolutePath}:/system/bin:/system/xbin:/product/bin:/vendor/bin"
                    curPath.startsWith("${vmBin.absolutePath}:") || curPath == vmBin.absolutePath -> curPath
                    else -> "${vmBin.absolutePath}:$curPath"
                }
                Os.setenv("PATH", newPath, true)
                val ioSummary = if (nativeIoActive) {
                    "NativeIO=active(/storage/emulated/0 -> ${sdcard.absolutePath}, slots=${ParadoxNativeIo.hookedSlotsCount})"
                } else {
                    "NativeIO=fallback(${sdcard.absolutePath})"
                }
                VirtualSpaceDebugger.log("VROOT", "VM Storage=$exposedExternalStorage | $ioSummary | VirtualRoot su=${suBin.isFile} | PATH prefixed with ${vmBin.absolutePath}", hostContext)
            }
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("VROOT", "Os.setenv failed: ${err.message}", hostContext)
        }

        return sdcard.absolutePath to vmBin.absolutePath
    }

    /**
     * Reverse-maps a resolved VM isolated storage path (`<vmRootfs>/sdcard/...`, including
     * `/data/data/...` <-> `/data/user/0/...` aliases) back to `/storage/emulated/0/...`
     * so `realpath()` / `File.getCanonicalPath()` / `getcwd()` present authentic Android storage paths.
     */
    internal fun reverseExternalStoragePath(path: String, vmSdcard: String): String {
        if (vmSdcard.isBlank() || path.isBlank()) return path
        val normalizedBase = vmSdcard.trimEnd('/')
        if (normalizedBase.isEmpty()) return path

        fun tryReverse(base: String): String? {
            if (path == base) return "/storage/emulated/0"
            if (path.startsWith("$base/")) {
                return "/storage/emulated/0" + path.substring(base.length)
            }
            return null
        }

        tryReverse(normalizedBase)?.let { return it }
        // Handle Android /data/user/0 <-> /data/data symlink equivalence cleanly
        val altBase = when {
            normalizedBase.startsWith("/data/user/0/") -> "/data/data/" + normalizedBase.removePrefix("/data/user/0/")
            normalizedBase.startsWith("/data/data/") -> "/data/user/0/" + normalizedBase.removePrefix("/data/data/")
            else -> null
        }
        if (altBase != null) {
            tryReverse(altBase)?.let { return it }
        }
        return path
    }

    /**
     * Rewrites host external storage paths (/storage/emulated/0, /sdcard, /mnt/sdcard,
     * and removable SD UUID mounts like /storage/3330-3535) into the active VM's isolated
     * virtual /sdcard directory.
     */
    internal fun rewriteExternalStoragePath(path: String, vmSdcard: String): String {
        if (vmSdcard.isBlank() || path.isBlank()) return path
        if (path.startsWith(vmSdcard)) return path
        val prefixes = arrayOf(
            "/storage/emulated/0",
            "/storage/self/primary",
            "/mnt/sdcard",
            "/sdcard",
            "/data/media/0",
        )
        for (prefix in prefixes) {
            if (path == prefix) return vmSdcard
            if (path.startsWith("$prefix/")) {
                return vmSdcard + path.substring(prefix.length)
            }
        }
        // Removable SD card UUID mount: /storage/XXXX-XXXX or /storage/XXXX-XXXX/...
        if (path.startsWith("/storage/") && path.length >= 18) {
            val volIdEnd = path.indexOf('/', 9).let { if (it < 0) path.length else it }
            val volId = path.substring(9, volIdEnd)
            if (volId.length == 9 && volId[4] == '-' &&
                volId.all { it == '-' || it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
            ) {
                return if (volIdEnd == path.length) vmSdcard else vmSdcard + path.substring(volIdEnd)
            }
        }
        return path
    }

    @Suppress("DEPRECATION")
    private fun decodeGuestIconBitmap(
        guestResources: Resources?,
        appInfo: ApplicationInfo,
    ): Bitmap? {
        val drawable: Drawable = runCatching {
            if (guestResources != null && appInfo.icon != 0) {
                guestResources.getDrawable(appInfo.icon, null)
            } else {
                null
            }
        }.getOrNull() ?: return null
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        return runCatching {
            val size = 192
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bmp
        }.getOrNull()
    }

    /** Milestone 26 launch parameters derived from the VM store layout (same as the launch trampoline). */
    data class VmGuestLaunchParams(
        val vmId: String,
        val vmRootfsDir: File,
        val apkPath: String,
        val splitPaths: Array<String>,
        val libDir: String,
        val dataDir: String,
        val label: String,
    )

    @Volatile private var crossGuestBootstrappedPkg: String? = null

    /** Pure JVM-testable recursion guard: a slot process bootstraps each cross-guest target at most once. */
    internal fun canBootstrapCrossGuest(alreadyBootstrappedPkg: String?, targetPkg: String): Boolean =
        targetPkg.isNotBlank() && alreadyBootstrappedPkg != targetPkg

    fun tryMarkCrossGuestBootstrap(targetPkg: String): Boolean {
        if (!canBootstrapCrossGuest(crossGuestBootstrappedPkg, targetPkg)) return false
        crossGuestBootstrappedPkg = targetPkg
        return true
    }

    /**
     * Milestone 26: Locates a VM-installed guest APK (base.apk + split_*.apk) across ALL VM stores
     * and derives the exact launch parameters the launch trampoline would use. Pure JVM-testable;
     * picks the NEWEST base.apk when several VMs contain the same guest. Returns null when the
     * guest is not installed in any VM (caller keeps its previous behavior).
     */
    fun resolveVmGuestLaunchParams(vmsRootDir: File, guestPkg: String, libSubdir: String): VmGuestLaunchParams? {
        if (guestPkg.isBlank() || !vmsRootDir.isDirectory) return null
        val safePkg = guestPkg.replace(Regex("[^A-Za-z0-9._-]"), "_")
        var bestBaseApk: File? = null
        var bestVmId = ""
        for (vmDir in vmsRootDir.listFiles() ?: emptyArray()) {
            if (!vmDir.isDirectory) continue
            val candidate = File(vmDir, "rootfs/data/app/$safePkg/base.apk")
            if (candidate.isFile && (bestBaseApk == null || candidate.lastModified() > bestBaseApk.lastModified())) {
                bestBaseApk = candidate
                bestVmId = vmDir.name
            }
        }
        val baseApk = bestBaseApk ?: return null
        val pkgDir = baseApk.parentFile ?: return null
        val vmRootfs = pkgDir.parentFile?.parentFile?.parentFile ?: return null
        val splits = pkgDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
            ?.sortedBy { it.name }
            ?.map { it.absolutePath }
            ?.toTypedArray()
            ?: emptyArray()
        return VmGuestLaunchParams(
            vmId = bestVmId,
            vmRootfsDir = vmRootfs,
            apkPath = baseApk.absolutePath,
            splitPaths = splits,
            libDir = File(pkgDir, libSubdir).absolutePath,
            dataDir = File(vmRootfs, "data/data/$safePkg").absolutePath,
            label = guestPkg.substringAfterLast('.').ifBlank { guestPkg },
        )
    }

    fun buildStubLaunchIntent(
        context: Context,
        targetIntent: Intent,
        targetActivityInfo: ActivityInfo,
        slot: Int = activeSlot,
    ): Intent {
        val stubClass = StubActivityRegistry.pickStub(slot, targetActivityInfo)
        StubActivityRegistry.recordStubLaunch(stubClass, targetActivityInfo.name)
        var outerFlags = targetIntent.flags
        if (StubActivityRegistry.shouldStripOuterSingleTopFlags(targetActivityInfo.name, StubActivityRegistry.topGuestActivityName)) {
            // Launching a DIFFERENT guest Activity class than the currently resumed Activity:
            // strip SINGLE_TOP / CLEAR_TOP from the outer stub wrapper ONLY (preserving full flags
            // inside EXTRA_STUB_TARGET_INTENT) so ATMS creates a new LaunchActivityItem instead of
            // collapsing Opera Beta's BrowserActivity -> WelcomeActivity into NewIntentItem!
            outerFlags = outerFlags and (Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).inv()
        }
        return Intent(context, stubClass).apply {
            putExtra(EXTRA_STUB_TARGET_INTENT, targetIntent)
            putExtra(EXTRA_STUB_TARGET_ACTIVITY_INFO, targetActivityInfo)
            addFlags(outerFlags)
        }
    }

    /**
     * Pure JVM-testable guard: rejects Play Core / Billing / GMS helper Activities that must NEVER
     * be chosen as a guest app's launcher Activity (e.g. Chrome's base.apk only declares
     * PlayCoreDialogWrapperActivity while its real browser launcher lives in split_chrome.apk).
     */
    internal fun isBogusLauncherActivity(className: String?): Boolean {
        val c = className?.trim().orEmpty()
        if (c.isEmpty()) return true
        return c.endsWith(".PlayCoreDialogWrapperActivity") ||
            c.endsWith(".ProxyBillingActivity") ||
            c.endsWith(".ProxyBillingActivityV2") ||
            c.endsWith(".SignInHubActivity") ||
            c.endsWith(".GoogleApiActivity")
    }

    @Suppress("DEPRECATION")
    private fun resolveLauncherActivity(
        pm: PackageManager,
        pkg: String,
        preferred: String,
        activities: Map<String, ActivityInfo>,
        baseApkFile: File,
        dexSplitPaths: List<String>,
    ): String {
        val normPref = if (preferred.isNotBlank()) normalizeComponent(pkg, preferred) else ""
        if (normPref.isNotBlank() && !isBogusLauncherActivity(normPref)) {
            if (normPref in activities) return normPref
            // Resolve <activity-alias> targetActivity if preferred points to an alias on host
            val aliasTarget = runCatching {
                pm.getActivityInfo(ComponentName(pkg, normPref), 0).targetActivity
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { normalizeComponent(pkg, it) }
            if (!aliasTarget.isNullOrBlank() && !isBogusLauncherActivity(aliasTarget)) return aliasTarget
            return normPref
        }

        // 1. Query host PackageManager launch intent (resolves Chrome's Main alias -> ChromeLauncherActivity!)
        runCatching {
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            val comp = launchIntent?.component
            if (comp != null) {
                val ai = runCatching { pm.getActivityInfo(comp, 0) }.getOrNull()
                val target = ai?.targetActivity?.takeIf { it.isNotBlank() } ?: comp.className
                val norm = normalizeComponent(pkg, target)
                if (norm.isNotBlank() && !isBogusLauncherActivity(norm)) {
                    return norm
                }
            }
        }

        // 2. Parse DEX splits + base.apk AXML for genuine MAIN+LAUNCHER Activity / activity-alias
        for (sp in dexSplitPaths) {
            val spMain = runCatching {
                com.paradox.vm.engine.ApkManifestParser.inspectApk(File(sp), pkg).mainActivity
            }.getOrDefault("")
            val norm = normalizeComponent(pkg, spMain)
            if (norm.isNotBlank() && !isBogusLauncherActivity(norm)) return norm
        }
        val baseMain = runCatching {
            com.paradox.vm.engine.ApkManifestParser.inspectApk(baseApkFile, pkg).mainActivity
        }.getOrDefault("")
        val normBase = normalizeComponent(pkg, baseMain)
        if (normBase.isNotBlank() && !isBogusLauncherActivity(normBase)) return normBase

        // 3. Fallback: pick first exported non-bogus Activity
        val exportedReal = activities.values.firstOrNull { it.exported && it.enabled && !isBogusLauncherActivity(it.name) }
        if (exportedReal != null) return exportedReal.name
        val anyReal = activities.keys.firstOrNull { !isBogusLauncherActivity(it) }
        if (anyReal != null) return anyReal
        return normPref.ifBlank { activities.keys.firstOrNull() ?: "" }
    }

    private fun normalizeComponent(pkg: String, name: String?): String {
        val raw = name?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return when {
            raw.startsWith('.') -> pkg + raw
            !raw.contains('.') -> "$pkg.$raw"
            else -> raw
        }
    }

    private fun ensureReadOnly(f: File) {
        if (f.canRead() && !f.canWrite()) return
        runCatching {
            f.setReadable(true, false)
            f.setWritable(false, false)
        }
    }

    internal const val GMS_SERVICE_BROKER_DESCRIPTOR = "com.google.android.gms.common.internal.IGmsServiceBroker"
    private const val BINDER_FIRST_CALL_TRANSACTION = 0x00000001
    private const val BINDER_LAST_CALL_TRANSACTION = 0x00ffffff

    private val localIpcWorker by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "paradox-local-ipc").apply { isDaemon = true }
        }
    }

    /**
     * Pure JVM-testable helper: returns true when a Binder transaction targets a void-return
     * `IGmsServiceBroker` method (e.g., `getService(IGmsCallbacks, GetServiceRequest)`,
     * `getDroidGuardService(...)`, `validateAccount(...)`) whose response is delivered via
     * `IGmsCallbacks.onPostInitComplete`.
     */
    internal fun isAsyncGmsBrokerTransaction(descriptor: String?, code: Int): Boolean {
        if (descriptor != GMS_SERVICE_BROKER_DESCRIPTOR) return false
        return code in BINDER_FIRST_CALL_TRANSACTION..BINDER_LAST_CALL_TRANSACTION
    }

    /**
     * Pure JVM-testable helper: builds the guest APK's own DEX path list WITHOUT appending
     * shared framework JARs (which must live in a parent `PathClassLoader` above `base.apk`
     * to match AOSP `BaseDexClassLoader` `sharedLibraryLoaders` delegation).
     */
    internal fun buildGuestApkDexPathList(
        effectiveApkPath: String,
        dexSplits: List<String>,
        isIsolatedSplits: Boolean,
    ): String = buildList {
        add(effectiveApkPath)
        if (!isIsolatedSplits) {
            addAll(dexSplits)
        }
    }.joinToString(File.pathSeparator)

    /**
     * Milestone 22: Wraps an `IGmsServiceBroker` Binder (`DroidGuardService`, `SafetyNetClientService`,
     * `UsageReportingService`, etc.) so `GmsClient.onServiceConnected()` running on the UI main thread
     * NEVER executes `IGmsServiceBroker.getService()` -> `IGmsCallbacks.onPostInitComplete()` ->
     * `GoogleApiManager.onInstanceConnected()` -> `DroidGuardHandleImpl` -> Volley `RequestFuture.get()`
     * synchronously on the main UI thread (which caused an 8s self-deadlock ANR when adding a 2nd Gmail
     * account in microG `LoginActivity`).
     */
    internal class AsyncGmsBrokerBinder(
        private val hostContext: Context,
        private val target: IBinder,
        private val svcLabel: String,
    ) : Binder() {
        override fun queryLocalInterface(descriptor: String): IInterface? = null

        override fun getInterfaceDescriptor(): String = GMS_SERVICE_BROKER_DESCRIPTOR

        override fun isBinderAlive(): Boolean = target.isBinderAlive

        override fun pingBinder(): Boolean = target.pingBinder()

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            target.linkToDeath(recipient, flags)
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            target.unlinkToDeath(recipient, flags)

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(GMS_SERVICE_BROKER_DESCRIPTOR)
                return true
            }
            if (!isAsyncGmsBrokerTransaction(GMS_SERVICE_BROKER_DESCRIPTOR, code)) {
                return target.transact(code, data, reply, flags)
            }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return target.transact(code, data, reply, flags)
            }
            val pIn = Parcel.obtain()
            pIn.appendFrom(data, 0, data.dataSize())
            pIn.setDataPosition(0)
            localIpcWorker.execute {
                val pOut = Parcel.obtain()
                try {
                    target.transact(code, pIn, pOut, flags)
                } catch (t: Throwable) {
                    VirtualSpaceDebugger.warn(
                        "SERVICE",
                        "AsyncGmsBroker($svcLabel, code=$code) error: ${t.javaClass.simpleName}: ${t.message}",
                        hostContext,
                    )
                } finally {
                    runCatching { pIn.recycle() }
                    runCatching { pOut.recycle() }
                }
            }
            reply?.writeNoException()
            return true
        }
    }

    /**
     * Milestone 38: guest-side ServiceConnection delivery with SURFACED failures.
     *
     * From the 17:17 logs: both delivery paths used a bare `runCatching` — a reflection failure
     * (or any dispatch throw) was swallowed silently, the guest's onServiceConnected never fired,
     * and the one client whose stall is fatal (Play Games connect: bound at :vgms at 17:16:45,
     * never transacted, watchdog SIGKILL at 412MB) left no trace. Now: a loud success marker for
     * games-classified binds, a root-cause warn on failure, and a raw IServiceConnection transact
     * fallback (connected(ComponentName, IBinder, dead), FIRST_CALL_TRANSACTION, FLAG_ONEWAY) that
     * bypasses reflection entirely.
     */
    internal object GuestBindDelivery {
        private const val I_SERVICE_CONNECTION_DESCRIPTOR = "android.app.IServiceConnection"

        /** Service classes whose stalled connection kills the game (Play Games connect chain).
         *  Pure String signature — JVM-testable without android.* mocks. */
        internal fun isConnectionCritical(className: String): Boolean =
            className.contains("games", ignoreCase = true)

        private fun reflectDispatch(serviceConn: Any, comp: ComponentName, binder: IBinder) {
            val m3 = VirtualSpaceReflect.findMethod(
                serviceConn.javaClass,
                "connected",
                ComponentName::class.java,
                IBinder::class.java,
                Boolean::class.javaPrimitiveType!!,
            )
            if (m3 != null) {
                VirtualSpaceReflect.invoke(serviceConn, m3, comp, binder, false)
            } else {
                val m2 = VirtualSpaceReflect.findMethod(
                    serviceConn.javaClass,
                    "connected",
                    ComponentName::class.java,
                    IBinder::class.java,
                )
                VirtualSpaceReflect.invoke(serviceConn, m2, comp, binder)
            }
        }

        /** Raw android.app.IServiceConnection dispatch — no reflection, pure binder protocol. */
        private fun rawDispatch(serviceConn: IBinder, comp: ComponentName, binder: IBinder) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(I_SERVICE_CONNECTION_DESCRIPTOR)
                comp.writeToParcel(data, 0)
                data.writeStrongBinder(binder)
                data.writeInt(0) // dead=false
                serviceConn.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY)
            } finally {
                data.recycle()
            }
        }

        fun deliver(
            context: Context?,
            logTag: String,
            serviceConn: Any,
            comp: ComponentName,
            binder: IBinder,
        ) {
            val reflected = runCatching {
                reflectDispatch(serviceConn, comp, binder)
                true
            }
            if (reflected.getOrDefault(false)) {
                if (isConnectionCritical(comp.className)) {
                    VirtualSpaceDebugger.log(
                        logTag,
                        "m38: onServiceConnected delivered (critical) svc=${comp.className} pkg=${comp.packageName}",
                        context,
                    )
                }
                return
            }
            val reflRoot = reflected.exceptionOrNull()?.let { VirtualSpaceDebugger.rootCause(it) }
            val fellBack = runCatching {
                rawDispatch(serviceConn as IBinder, comp, binder)
                true
            }
            val fbRoot = fellBack.exceptionOrNull()?.let { VirtualSpaceDebugger.rootCause(it) }
            if (fellBack.getOrDefault(false)) {
                VirtualSpaceDebugger.log(
                    logTag,
                    "m38: onServiceConnected delivered via RAW transact fallback svc=${comp.className} pkg=${comp.packageName} (reflection=${reflRoot?.javaClass?.simpleName})",
                    context,
                )
            } else {
                VirtualSpaceDebugger.warn(
                    logTag,
                    "m38: onServiceConnected DELIVERY FAILED svc=${comp.className} pkg=${comp.packageName} reflection=${reflRoot?.let { "${it.javaClass.simpleName}: ${it.message}" }} fallback=${fbRoot?.let { "${it.javaClass.simpleName}: ${it.message}" }}",
                    context,
                )
            }
        }
    }

    internal fun wrapBinderIfGmsBroker(hostContext: Context, binder: IBinder, svcLabel: String): IBinder {        if (binder is AsyncGmsBrokerBinder) return binder
        val desc = runCatching { binder.interfaceDescriptor }.getOrNull()
        return if (desc == GMS_SERVICE_BROKER_DESCRIPTOR) {
            AsyncGmsBrokerBinder(hostContext.applicationContext ?: hostContext, binder, svcLabel)
        } else {
            binder
        }
    }

    /**
     * Discovers standard Android shared runtime JARs (such as org.apache.http.legacy.jar,
     * which supplies org.apache.commons.logging.LogFactory & org.apache.http.* on Android 9-16).
     */
    internal fun discoverSharedFrameworkJars(appInfo: ApplicationInfo?): List<String> {
        val candidates = LinkedHashSet<String>()
        appInfo?.sharedLibraryFiles?.forEach { if (it.isNotBlank()) candidates += it }
        listOf(
            "/system/framework/org.apache.http.legacy.jar",
            "/system/framework/org.apache.http.legacy.boot.jar",
            "/system/framework/android.test.base.jar",
            "/system/framework/android.test.mock.jar",
            "/system/framework/android.test.runner.jar",
            "/system_ext/framework/androidx.window.extensions.jar",
            "/system_ext/framework/androidx.window.sidecar.jar",
        ).forEach { candidates += it }
        return candidates.filter { path ->
            val f = File(path)
            f.isFile && f.canRead()
        }
    }

    /**
     * Resolves an `<activity-alias>` class name (e.g. `com.google.android.apps.chrome.Main`) to
     * its real target Activity class name (`org.chromium.chrome.browser.document.ChromeLauncherActivity`).
     */
    fun resolveGuestActivityAlias(className: String?): String? {
        val raw = className?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val guest = activeGuest
        val norm = if (guest != null) normalizeComponent(guest.packageName, raw) else raw
        val mapped = activeGuestAliases[norm]
            ?: activeGuestActionIndex?.resolveActivityAlias(norm)
            ?: guest?.activities?.get(norm)?.targetActivity?.takeIf { it.isNotBlank() }?.let {
                normalizeComponent(guest.packageName, it)
            }
        return mapped?.takeIf { it.isNotBlank() && it != norm }
    }

    private fun buildOrLookupGuestActivityInfo(guest: LoadedGuestApp, className: String): ActivityInfo {
        val norm = normalizeComponent(guest.packageName, className)
        val resolvedTarget = resolveGuestActivityAlias(norm) ?: norm
        val existing = guest.activities[resolvedTarget] ?: guest.activities[norm]
        if (existing != null) {
            if (existing.name != resolvedTarget) {
                return ActivityInfo(existing).apply {
                    name = resolvedTarget
                    packageName = guest.packageName
                    applicationInfo = guest.applicationInfo
                    processName = guest.applicationInfo.processName
                }
            }
            return existing
        }
        return ActivityInfo().apply {
            packageName = guest.packageName
            name = resolvedTarget
            applicationInfo = guest.applicationInfo
            processName = guest.applicationInfo.processName
            theme = guest.applicationInfo.theme
            exported = true
            enabled = true
        }
    }

    fun resolveActivityInGuest(intent: Intent?): ActivityInfo? {
        val guest = activeGuest ?: return null
        if (intent == null) return null
        val comp: ComponentName? = intent.component
        if (comp != null) {
            val norm = normalizeComponent(guest.packageName, comp.className)
            val isAlias = activeGuestAliases.containsKey(norm) || activeGuestActionIndex?.resolveActivityAlias(norm) != null
            if (comp.packageName == guest.packageName || norm in guest.activities || isAlias) {
                return buildOrLookupGuestActivityInfo(guest, norm)
            }
            return null
        }

        val targetPkg = intent.`package`
        if (targetPkg != null && targetPkg != guest.packageName) {
            return null
        }

        val action = intent.action.orEmpty()
        val scheme = intent.data?.scheme?.lowercase().orEmpty()
        val idx = activeGuestActionIndex

        // 1. Custom non-http(s) URI scheme registered by this guest (e.g. deepseek://, chrome://)
        if (scheme.isNotBlank() && scheme != "http" && scheme != "https") {
            val schemeAct = idx?.resolveActivityByScheme(scheme)
            if (!schemeAct.isNullOrBlank()) {
                return buildOrLookupGuestActivityInfo(guest, schemeAct)
            }
        }

        // 2. HTTP/HTTPS ACTION_VIEW when the active guest ITSELF is a browser (Chrome / Opera Beta):
        //    keep implicit/self browser URLs inside this guest browser instead of escaping to host!
        val isHttpView = (scheme == "http" || scheme == "https") &&
            (action == Intent.ACTION_VIEW || action == "android.nfc.action.NDEF_DISCOVERED" || action.isEmpty())
        if (isHttpView) {
            if (VirtualSpaceHooks.isGuestBrowserApp(guest.packageName, idx)) {
                val browserAct = idx?.resolveActivityByScheme(scheme)
                    ?: idx?.resolveActivityClass(Intent.ACTION_VIEW)
                    ?: guest.launcherActivity
                if (browserAct.isNotBlank()) {
                    return buildOrLookupGuestActivityInfo(guest, browserAct)
                }
            }
            return null
        }

        // 3. Explicit package == guest.packageName: prefer manifest action match, fallback to launcher
        if (targetPkg == guest.packageName) {
            val actMatch = idx?.resolveActivityClass(action)
            if (!actMatch.isNullOrBlank()) {
                return buildOrLookupGuestActivityInfo(guest, actMatch)
            }
            if (guest.launcherActivity.isNotBlank()) {
                return buildOrLookupGuestActivityInfo(guest, guest.launcherActivity)
            }
            return null
        }

        // 4. Implicit guest-private/custom action (never hijack generic cross-app OS actions)
        if (action.isNotBlank() &&
            action != Intent.ACTION_VIEW &&
            action != Intent.ACTION_MAIN &&
            action != Intent.ACTION_CHOOSER &&
            action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE &&
            action != Intent.ACTION_GET_CONTENT &&
            action != Intent.ACTION_OPEN_DOCUMENT &&
            action != Intent.ACTION_CREATE_DOCUMENT
        ) {
            val actMatch = idx?.resolveActivityClass(action)
            if (!actMatch.isNullOrBlank()) {
                return buildOrLookupGuestActivityInfo(guest, actMatch)
            }
        }
        return null
    }
}
