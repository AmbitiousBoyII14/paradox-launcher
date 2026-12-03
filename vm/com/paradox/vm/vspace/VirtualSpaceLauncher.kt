/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.app.ActivityManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.core.content.FileProvider
import com.paradox.vm.engine.ApkManifestParser
import com.paradox.vm.engine.GuestAppEntry
import java.io.File

class Arm32EngineRequiredException(
    val appLabel: String,
    val appPkg: String,
    val deviceSupports32Bit: Boolean,
) : IllegalStateException(
    if (deviceSupports32Bit) {
        "$appLabel is a 32-bit-only (armeabi-v7a) app. Install Paradox VM 32-bit Engine once to launch 32-bit apps automatically from Paradox VM."
    } else {
        "$appLabel is a 32-bit-only (armeabi-v7a) app, and this device's CPU/OS is 64-bit-only (no 32-bit Zygote)."
    },
)

/**
 * Main-process controller for Paradox Full-Screen Virtual Space.
 * Allocates isolated :vp0..:vp3 processes, clears stale crashed tasks via ActivityManager.appTasks,
 * resolves real Launcher Activities + split APKs, seamlessly bridges 32-bit-only APKs to the
 * native ARM32 engine when installed, and launches the actual Android APK full-screen.
 */
object VirtualSpaceLauncher {
    const val ARM32_HELPER_PKG = "com.paradox.vm.arm32"
    const val ARM32_ENGINE_DOWNLOAD_URL =
        "https://github.com/AmbitiousBoyII14/paradox-vm/releases/latest/download/paradox-vm-arm32-release.apk"

    private val slotPackages = arrayOfNulls<String>(StubActivityRegistry.SLOT_COUNT)
    private val keepAliveLock = Any()
    private var activeKeepAliveSlot: Int = -1
    private var activeKeepAliveConn: ServiceConnection? = null
    private var nextSlot = 0

    /**
     * m45: a freshly launched slot is parked for this long so the startup window is not policed
     * (guest boot, PairIP/licence handshake, Unity engine init all legitimately take 10-30s).
     */
    private const val LATE_LOADER_GRACE_MS = 45_000L

    /**
     * v2.12: how long a resumed guest may draw nothing before we call the window black and restart it.
     * Deliberately generous — games legitimately stall in a native call — but an infinite black window
     * with no traffic is never useful.
     */
    private const val BLACK_SCREEN_THRESHOLD_MS = 30_000L

    /**
     * m45: how long a slot may sit with an *empty, never-drawn* activity before the launcher
     * reaps it. Without this the "stuck on loading forever" state simply persisted until Vivo's
     * LMK noticed the dead weight (observed: Zombie Catchers + 3 Takashi slots alive at once,
     * then `LOW_MEMORY - too many VPs open`).
     */
    private const val LATE_LOADER_RENDER_DEADLINE_MS = 75_000L

    /**
     * m47: bounded relaunch budget per guest package (see [shouldSuppressRelaunch]).
     *
     * m48: tightened from 2-in-120s to 1-in-60s. The device log for 2026-12-03 02:44 shows the
     * guest being relaunched 5 s after it aborted, i.e. BEFORE m47's budget existed, and the
     * relaunch always landed on a fresh :vpN with the same broken bootstrap. One retry inside a
     * minute is enough for a genuinely transient failure (a slow LMK, a race) and short enough
     * that a start-up loop cannot hide the first crash.
     */
    /**
     * v31: a launch that never reached the guest is NOT a retry.
     *
     * The budget used to be 1 retry per 60 s, counted on every launch attempt. On the reference device
     * a single tap on an icon produced three launches (the icon, then LauncherControl, then Android's
     * own task restoration), the expensive pre-flight ran three times, the guest process was torn down
     * in between by slot cleanup, and the third tap was then refused with "failed 2 times in the last
     * 60s during start-up". The user sees that as "it just says it failed and never opens".
     *
     * Both the budget and the window are widened, and a launch that reaches the trampoline clears the
     * package's history (see [noteSlotHandedToGuest]), so only genuinely-crashing guests are ever
     * suppressed.
     */
    private const val MAX_RELAUNCH_ATTEMPTS = 4
    private const val RELAUNCH_WINDOW_MS = 8_000L

    private val relaunchTimestamps = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<Long>>()

    private val slotLaunchAtMs = LongArray(StubActivityRegistry.SLOT_COUNT)

    /** v2.12: last time each slot drew a frame (0 = never). See [isBlackScreened]. */
    private val slotLastFrameAtMs = LongArray(StubActivityRegistry.SLOT_COUNT)

    /**
     * Pure JVM-testable reaper decision. Returns true when a slot that launched at
     * [launchedAtMs] has still not drawn a frame ([hasRendered] == false) past the deadline.
     * Unknown launch time (0) never reaps — we only kill slots we timed ourselves.
     */
    internal fun shouldReapLateLoader(
        launchedAtMs: Long,
        nowMs: Long,
        hasRendered: Boolean,
        graceMs: Long = LATE_LOADER_GRACE_MS,
        deadlineMs: Long = LATE_LOADER_RENDER_DEADLINE_MS,
    ): Boolean {
        if (hasRendered) return false
        if (launchedAtMs <= 0L) return false
        val elapsed = nowMs - launchedAtMs
        if (elapsed < graceMs) return false
        return elapsed >= deadlineMs
    }

    /**
     * m47: relaunch-loop breaker for the host launcher.
     *
     * Field data (2026-12-03 02:02): Zombie Catchers aborted natively at 02:02:37 while the
     * Play-Games `GoogleApiHandler` thread was marshalling a binder. The launcher — and Android's
     * own task restoration — relaunched it into :vp1, then :vp2, and every relaunch into a fresh
     * `:vpN` process re-ran the exact same JNI/ACL bootstrap that had just failed, capping each
     * attempt at ~6-10 s and never letting the guest reach its own error UI.
     *
     * A relaunch of the same package inside [windowMs] of the previous launch for that package is
     * therefore only allowed [maxRetries] times; after that the host must surface the crash instead
     * of respawning. Pure function so the loop is covered without a device.
     */
    internal fun shouldSuppressRelaunch(
        previousLaunchesMs: List<Long>,
        nowMs: Long,
        maxRetries: Int = MAX_RELAUNCH_ATTEMPTS,
        windowMs: Long = RELAUNCH_WINDOW_MS,
    ): Boolean {
        if (maxRetries < 0) return false
        val recent = previousLaunchesMs.filter { it > 0L && nowMs >= it && (nowMs - it) <= windowMs }
        return recent.size > maxRetries
    }

    /** Records a launch of [pkg] and returns true when the caller must NOT relaunch it now. */
    internal fun shouldSuppressRelaunchOf(pkg: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val stamps = relaunchTimestamps.getOrPut(pkg) { java.util.concurrent.CopyOnWriteArrayList() }
        val suppress = shouldSuppressRelaunch(stamps.toList(), nowMs)
        stamps.add(nowMs)
        // Trim so a long-lived host never grows the map without bound.
        val cutoff = nowMs - RELAUNCH_WINDOW_MS
        stamps.removeAll { it < cutoff }
        if (stamps.isEmpty()) relaunchTimestamps.remove(pkg)
        if (suppress) {
            VirtualSpaceDebugger.warn(
                "LAUNCHER",
                "m47: suppressing relaunch of $pkg — ${stamps.size} attempts inside " +
                    "${RELAUNCH_WINDOW_MS / 1000}s. The guest is failing during its own start-up; " +
                    "respawning it only repeats the same abort. Show the crash report instead.",
                null,
            )
        }
        return suppress
    }

    /**
     * Called by the render watchdog when a guest finally draws real content, so the reaper never
     * touches a slow-but-working game.
     */
    /**
     * v31: called from the slot trampoline the moment the guest process has been handed the launch.
     * A guest that got this far is bootstrapping normally, so its relaunch history is cleared — the
     * budget only exists to stop respawn storms, never to block a first-class launch.
     */
    fun noteSlotHandedToGuest(pkg: String) {
        relaunchTimestamps.remove(pkg)
        VirtualSpaceDebugger.log("LAUNCHER", "v31: launch of $pkg reached the guest; relaunch budget cleared", null)
    }

    fun noteSlotRendered(slot: Int) {
        if (slot in slotLaunchAtMs.indices) slotLaunchAtMs[slot] = 0L
        noteSlotFrame(slot)
    }

    /**
     * Reaps guest slots that launched but never rendered. Runs in the MAIN process only; each
     * victim is marked as an intentional kill first so [VirtualSpaceDebugger.harvestProcessExits]
     * records it as lifecycle, not as a crash.
     */
    fun reapLateLoaders(context: Context, renderedSlots: Set<Int>): List<Int> {
        val now = System.currentTimeMillis()
        val reaped = ArrayList<Int>()
        for (slot in slotLaunchAtMs.indices) {
            val launchedAt = slotLaunchAtMs[slot]
            if (launchedAt <= 0L) continue
            val pkg = slotPackages.getOrNull(slot) ?: continue
            if (!shouldReapLateLoader(launchedAt, now, hasRendered = slot in renderedSlots)) continue
            VirtualSpaceDebugger.warn(
                "LATE_LOADER",
                "Reaping :vp$slot — $pkg launched ${(now - launchedAt) / 1000}s ago and never drew a frame " +
                    "(stuck on loading); releasing it instead of waiting for the LMK",
                context,
            )
            killSlotProcess(context, slot, reason = "late_loader_stalled")
            slotLaunchAtMs[slot] = 0L
            reaped += slot
        }
        return reaped
    }

    /**
     * v2.12, pure and JVM-testable: is a guest BLACK-SCREENED?
     *
     * Different from a late loader. A late loader never drew anything. The reported Gmail / Play Store
     * black screens are the other shape: the process is alive, an activity is resumed, it drew fine
     * at first — and then stopped drawing entirely. Nothing crashed, so `classifyProcessExit` never
     * saw it and the late-loader reaper skipped it because `hasRendered` was true. The user just
     * stared at black until the LMK or an ANR.
     */
    internal fun isBlackScreened(
        lastFrameAtMs: Long,
        nowMs: Long,
        hasResumedActivity: Boolean,
        thresholdMs: Long = BLACK_SCREEN_THRESHOLD_MS,
    ): Boolean {
        if (!hasResumedActivity) return false
        if (lastFrameAtMs <= 0L) return false
        return nowMs - lastFrameAtMs >= thresholdMs
    }

    /**
     * v2.12: record that a guest drew a frame, so a black screen can be told apart from "still
     * starting". Called from the render tracker for every reported frame.
     */
    fun noteSlotFrame(slot: Int) {
        if (slot in slotLastFrameAtMs.indices) slotLastFrameAtMs[slot] = System.currentTimeMillis()
    }

    /** v2.12: reason string plus a one-line diagnosis, so the crash report names the black screen. */
    fun reapBlackScreenedSlots(context: Context, resumedSlots: Set<Int>): List<Int> {
        val now = System.currentTimeMillis()
        val reaped = ArrayList<Int>()
        for (slot in slotLastFrameAtMs.indices) {
            val last = slotLastFrameAtMs[slot]
            val pkg = slotPackages.getOrNull(slot) ?: continue
            if (!isBlackScreened(last, now, hasResumedActivity = slot in resumedSlots)) continue
            VirtualSpaceDebugger.warn(
                "BLACK_SCREEN",
                ":vp$slot — $pkg is alive with a resumed activity but has drawn nothing for " +
                    "${(now - last) / 1000}s. Killing it: a black window with a live process is worse " +
                    "than an honest restart.",
                context,
            )
            killSlotProcess(context, slot, reason = "black_screen")
            slotLastFrameAtMs[slot] = 0L
            reaped += slot
        }
        return reaped
    }

    fun isArm32OnlyApp(nativeAbis: List<String>): Boolean {
        if (nativeAbis.isEmpty()) return false
        val has32 = nativeAbis.any { it.startsWith("armeabi") }
        val has64 = nativeAbis.any { it == "arm64-v8a" }
        return has32 && !has64
    }

    fun needsArm32Bridge(nativeAbis: List<String>, processIs64Bit: Boolean = runCatching { Process.is64Bit() }.getOrDefault(true)): Boolean =
        processIs64Bit && isArm32OnlyApp(nativeAbis)

    fun deviceSupportsArm32(): Boolean = runCatching {
        Build.SUPPORTED_32_BIT_ABIS.any { it.startsWith("armeabi") }
    }.getOrDefault(false)

    fun isArm32EngineInstalled(context: Context): Boolean = runCatching {
        context.packageName == ARM32_HELPER_PKG ||
            context.packageManager.getPackageInfo(ARM32_HELPER_PKG, 0) != null
    }.getOrDefault(false)

    fun isParadoxCustomFramebufferApk(app: GuestAppEntry): Boolean {
        if (app.isBuiltIn) return true
        return app.packageName == "com.paradox.paint" || app.packageName == "com.paradox.sample"
    }

    /**
     * Seamlessly delegates a 32-bit-only guest APK from Universal 64-bit Paradox VM (`com.paradox.vm`)
     * into the installed native 32-bit companion engine (`com.paradox.vm.arm32`) via FileProvider URIs.
     */
    fun launchViaArm32Bridge(
        context: Context,
        vmDir: File,
        vmId: String,
        app: GuestAppEntry,
    ): Result<String> = runCatching {
        val safePkg = app.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val pkgDir = File(vmDir, "rootfs/data/app/$safePkg")
        val baseApk = File(pkgDir, "base.apk")
        require(baseApk.isFile) { "APK file missing: ${baseApk.absolutePath}" }

        val files = buildList {
            add(baseApk)
            pkgDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
                ?.sortedBy { it.name }
                ?.let { addAll(it) }
        }
        val authority = "${context.packageName}.fileprovider"
        val uris = files.map { FileProvider.getUriForFile(context, authority, it) }
        val clip = ClipData.newUri(context.contentResolver, app.packageName, uris.first()).apply {
            for (i in 1 until uris.size) {
                addItem(ClipData.Item(uris[i]))
            }
        }
        val launcherAct = app.mainActivity.takeIf { it.isNotBlank() }
            ?: runCatching { ApkManifestParser.inspectApk(baseApk, safePkg).mainActivity }.getOrDefault("")

        val intent = Intent(Arm32BridgeActivity.ACTION_BRIDGE_LAUNCH).apply {
            component = ComponentName(ARM32_HELPER_PKG, "com.paradox.vm.vspace.Arm32BridgeActivity")
            clipData = clip
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(VirtualSpaceRuntime.EXTRA_VM_ID, vmId)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG, app.packageName)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL, app.label)
            putExtra(VirtualSpaceRuntime.EXTRA_TARGET_ACTIVITY, launcherAct)
            putExtra(Arm32BridgeActivity.EXTRA_BRIDGE_FILE_NAMES, files.map { it.name }.toTypedArray())
            putExtra(Arm32BridgeActivity.EXTRA_BRIDGE_FILE_SIZES, files.map { it.length() }.toLongArray())
        }
        VirtualSpaceDebugger.log(
            "ARM32_BRIDGE",
            "Bridging 32-bit app ${app.label} (${app.packageName}) -> $ARM32_HELPER_PKG (${files.size} APK files)",
            context,
        )
        context.startActivity(intent)
        "Launched ${app.label} via Paradox 32-bit Engine"
    }

    /**
     * Launches the actual installed guest APK full-screen inside an isolated :vp0..:vp3 process.
     * Automatically bridges 32-bit-only APKs from 64-bit Universal Paradox VM to the 32-bit engine.
     */
    fun launchApkFullScreen(
        context: Context,
        vmDir: File,
        vmId: String,
        app: GuestAppEntry,
    ): Result<String> = runCatching {
        // Automatic 32-bit engine routing when launching an armeabi-v7a-only APK inside 64-bit Paradox VM
        if (needsArm32Bridge(app.nativeAbis)) {
            if (isArm32EngineInstalled(context)) {
                return launchViaArm32Bridge(context, vmDir, vmId, app)
            }
            throw Arm32EngineRequiredException(
                appLabel = app.label,
                appPkg = app.packageName,
                deviceSupports32Bit = deviceSupportsArm32(),
            )
        }

        val safePkg = app.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val pkgDir = File(vmDir, "rootfs/data/app/$safePkg")
        val baseApk = File(pkgDir, "base.apk")
        require(baseApk.isFile) { "APK file missing: ${baseApk.absolutePath}" }

        // Ensure Android 14-16 Safer DCL (0444 read-only) without redundant chmod syscalls
        if (!baseApk.canRead() || baseApk.canWrite()) {
            baseApk.setReadable(true, false)
            baseApk.setWritable(false, false)
        }

        val splits = pkgDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
            ?.sortedBy { it.name }
            ?.onEach {
                if (!it.canRead() || it.canWrite()) {
                    it.setReadable(true, false)
                    it.setWritable(false, false)
                }
            }
            ?.map { it.absolutePath }
            ?.toTypedArray()
            ?: emptyArray()

        val libDir = File(pkgDir, VirtualSpaceRuntime.currentProcessLibSubdir()).apply { mkdirs() }
        val dataDir = File(vmDir, "rootfs/data/data/$safePkg").apply { mkdirs() }

        // Fast-path: use pre-parsed mainActivity from install-time meta.json (0 ms on main thread!).
        // Only fall back to scanning the base APK ZIP if mainActivity wasn't recorded.
        val launcherAct = app.mainActivity.takeIf { it.isNotBlank() }
            ?: runCatching { ApkManifestParser.inspectApk(baseApk, safePkg).mainActivity }.getOrDefault("")

        // Harvest any unseen native/silent deaths from earlier guest runs before allocating the next slot
        runCatching { VirtualSpaceDebugger.harvestProcessExits(context) }

        // m45: a guest that launched and never drew a frame is the "stuck on loading" state —
        // release it before claiming another slot, otherwise these accumulate until the LMK
        // mass-kills everything (observed: 3 frozen slots + LOW_MEMORY).
        reapStalledSlots(context, StubActivityRegistry.RenderTracker.snapshot())

        // Allocate a fresh :vp* slot and remove any stale crashed tasks from that slot
        // m47: refuse a relaunch loop. Without this the host respawns a guest that aborts during
        // start-up into a new :vpN every few seconds (Zombie Catchers 2026-12-03 02:02:37 -> :vp1
        // -> :vp2), which hides the original crash and burns a fresh process each time.
        if (shouldSuppressRelaunchOf(app.packageName)) {
            throw IllegalStateException(
                "${app.label} failed ${MAX_RELAUNCH_ATTEMPTS + 1} times in the last " +
                    "${RELAUNCH_WINDOW_MS / 1000}s during start-up. Not relaunching it again — " +
                    "open the crash report for the first failure instead of repeating it.",
            )
        }

        val slot = allocateFreshSlot(context, app.packageName)
        VirtualSpaceDebugger.recordSlotLaunch(context, slot, app.packageName, app.label)
        val trampoline = StubActivityRegistry.trampolineForSlot(slot)
        VirtualSpaceDebugger.log(
            "LAUNCHER",
            "Requesting full-screen launch: ${app.label} (${app.packageName}) slot=:vp$slot act=$launcherAct splits=${splits.size}",
            context,
        )

        val intent = Intent(context, trampoline).apply {
            // CLEAR_TASK + MULTIPLE_TASK guarantees Android NEVER resurrects a dead StubActivity from a previous app!
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
            )
            putExtra(VirtualSpaceRuntime.EXTRA_VM_ID, vmId)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG, app.packageName)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL, app.label)
            putExtra(VirtualSpaceRuntime.EXTRA_APK_PATH, baseApk.absolutePath)
            putExtra(VirtualSpaceRuntime.EXTRA_SPLIT_PATHS, splits)
            putExtra(VirtualSpaceRuntime.EXTRA_LIB_DIR, libDir.absolutePath)
            putExtra(VirtualSpaceRuntime.EXTRA_DATA_DIR, dataDir.absolutePath)
            putExtra(VirtualSpaceRuntime.EXTRA_TARGET_ACTIVITY, launcherAct)
            putExtra(VirtualSpaceRuntime.EXTRA_SLOT, slot)
        }
        context.startActivity(intent)
        "Launched ${app.label} full-screen in Virtual Space (:vp$slot)"
    }.onFailure { err ->
        if (err !is Arm32EngineRequiredException) {
            VirtualSpaceDebugger.recordCrash(
                context = context,
                guestLabel = app.label,
                guestPkg = app.packageName,
                stage = "Host Launcher pre-flight",
                throwable = err,
            )
        }
    }

    /**
     * Optional fallback: hand the .apk to Android's native PackageInstaller via FileProvider.
     */
    fun installViaAndroidSystem(context: Context, apkFile: File): Result<Unit> = runCatching {
        require(apkFile.isFile) { "APK not found: ${apkFile.absolutePath}" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun keepAliveServiceForSlot(slot: Int): Class<*> = when (slot.mod(StubActivityRegistry.SLOT_COUNT)) {
        0 -> VirtualSlotKeepAliveServiceP0::class.java
        1 -> VirtualSlotKeepAliveServiceP1::class.java
        2 -> VirtualSlotKeepAliveServiceP2::class.java
        else -> VirtualSlotKeepAliveServiceP3::class.java
    }

    private fun unbindSlotPriorityKeepAlive(context: Context) {
        synchronized(keepAliveLock) {
            val conn = activeKeepAliveConn ?: return
            activeKeepAliveConn = null
            activeKeepAliveSlot = -1
            runCatching { context.applicationContext.unbindService(conn) }
        }
    }

    /**
     * Binds [VirtualSlotKeepAliveServiceP0..P3] with BIND_IMPORTANT | BIND_ABOVE_CLIENT so
     * Android / Vivo LMK keeps the active guest `:vpX` process at high priority during
     * trampoline handoffs, orientation switches, and heavy native game initialization.
     */
    private fun bindSlotPriorityKeepAlive(context: Context, slot: Int) {
        synchronized(keepAliveLock) {
            unbindSlotPriorityKeepAlive(context)
            val appCtx = context.applicationContext
            val svcIntent = Intent(appCtx, keepAliveServiceForSlot(slot))
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    VirtualSpaceDebugger.log("PRIORITY", "Bound high-priority keepalive for :vp$slot", appCtx)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    // Unbind immediately so Android NEVER auto-respawns a zombie empty :vpX process
                    // after a guest app exits cleanly!
                    unbindSlotPriorityKeepAlive(appCtx)
                }
            }
            val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_ABOVE_CLIENT
            val ok = runCatching { appCtx.bindService(svcIntent, conn, flags) }.getOrDefault(false)
            if (ok) {
                activeKeepAliveSlot = slot
                activeKeepAliveConn = conn
            }
        }
    }

    /**
     * m45: main-process entry point for LATE_LOADER reaping. [renderedSlots] comes from a probe
     * (or is empty when nothing has been reported yet); stalls are logged either way so the
     * runtime log names the frozen slot instead of only the eventual LMK kill.
     */
    fun reapStalledSlots(context: Context, renderedSlots: Set<Int> = emptySet()) {
        runCatching { reapLateLoaders(context, renderedSlots) }
            .onFailure { err ->
                VirtualSpaceDebugger.warn(
                    "LATE_LOADER",
                    "reapStalledSlots failed: ${err.javaClass.simpleName}: ${err.message}",
                    context,
                )
            }
    }

    private fun allocateFreshSlot(context: Context, pkg: String): Int {
        // Single active :vp policy: ALWAYS terminate every previous :vp* slot before launching a new
        // guest app so we NEVER accumulate 4 simultaneous 150-200MB :vp processes that trigger Vivo LMK!
        unbindSlotPriorityKeepAlive(context)
        // If launching microG Services or microG Companion UI directly, stop :vgms first to prevent
        // SQLite DB lock contention and ensure :vgms reloads fresh settings/accounts afterwards.
        if (pkg == VirtualMicroGClient.PKG_GMS || pkg == VirtualMicroGClient.PKG_VENDING) {
            killMicroGHostProcess(context)
        }
        // v2.12: DO NOT kill every slot blindly — kill the ones that are actually holding a guest.
        //
        // The unconditional loop also killed the slot whose LAST use had ended long ago, so a launch
        // could terminate a process it never owned. Worse, if `nextSlot` happened to point at a slot
        // that still had a live guest, the caller got that slot's residual task and a process that was
        // just killed under it — the black screen reported on "Take me to Gmail" and on Play Store
        // (2026-12-03 12:46-12:51, three such kills: 12:50:06, 12:50:13, 12:50:45).
        val chosen = (nextSlot++).mod(StubActivityRegistry.SLOT_COUNT)
        for (i in 0 until StubActivityRegistry.SLOT_COUNT) {
            val holdsGuest = slotPackages.getOrNull(i) != null
            if (i == chosen && !holdsGuest) continue // nothing to reap; leave the slot alone
            killSlotProcess(context, i, reason = if (i == chosen) "reuse_slot" else "single_vp_cleanup")
        }
        slotPackages[chosen] = pkg
        // m45: remember when this slot started so a guest that never renders can be reaped
        // instead of sitting frozen on its loading screen until the LMK fires.
        slotLaunchAtMs[chosen] = System.currentTimeMillis()
        bindSlotPriorityKeepAlive(context, chosen)
        return chosen
    }

    fun killMicroGHostProcess(context: Context) {
        val targetProc = "${context.packageName}:vgms"
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            am.runningAppProcesses?.forEach { p ->
                if (p.processName == targetProc && p.pid != Process.myPid()) {
                    VirtualSpaceDebugger.log("VGMS_HOST", "Stopping :vgms (pid=${p.pid}) so microG UI / reload runs cleanly", context)
                    Process.killProcess(p.pid)
                }
            }
        }
    }

    fun finishVirtualAppTasks(context: Context, slotFilter: Int? = null) {
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val tag = slotFilter?.let { "P$it" }
            am.appTasks?.forEach { appTask ->
                val info = runCatching { appTask.taskInfo }.getOrNull() ?: return@forEach
                val baseCls = info.baseIntent?.component?.className.orEmpty()
                val topCls = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    info.topActivity?.className.orEmpty()
                } else {
                    ""
                }
                val combined = "$baseCls $topCls"
                val isVirtual = combined.contains("StubActivity") || combined.contains("VirtualLaunchTrampoline")
                val matchesSlot = tag == null || combined.contains(tag)
                if (isVirtual && matchesSlot) {
                    runCatching { appTask.finishAndRemoveTask() }
                }
            }
        }
    }

    fun killSlotProcess(context: Context, slot: Int, reason: String = "slot_kill") {
        synchronized(keepAliveLock) {
            if (activeKeepAliveSlot == slot) {
                unbindSlotPriorityKeepAlive(context)
            }
        }
        finishVirtualAppTasks(context, slotFilter = slot)
        val targetProc = "${context.packageName}:vp$slot"
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            am.runningAppProcesses?.forEach { p ->
                if (p.processName == targetProc && p.pid != Process.myPid()) {
                    VirtualSpaceDebugger.markIntentionalKill(context, p.pid, slot, reason)
                    Process.killProcess(p.pid)
                }
            }
        }
        if (slot in slotPackages.indices) slotPackages[slot] = null
        if (slot in slotLaunchAtMs.indices) slotLaunchAtMs[slot] = 0L
    }

    fun killAllVirtualProcesses(context: Context) {
        unbindSlotPriorityKeepAlive(context)
        finishVirtualAppTasks(context, slotFilter = null)
        for (i in 0 until StubActivityRegistry.SLOT_COUNT) {
            killSlotProcess(context, i, reason = "kill_all")
            slotPackages[i] = null
        }
        killMicroGHostProcess(context)
    }
}
