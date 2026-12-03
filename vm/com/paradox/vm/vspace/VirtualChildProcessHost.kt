/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Milestone 19: Multi-Process Virtual Child Service Engine (`:vc0..:vc7`).
 *
 * Chromium-based browsers (Google Chrome, Opera / Opera Beta, Brave, Microsoft Edge, Vivaldi)
 * spawn separate Android child processes (`PrivilegedProcessService*` for GPU/Network and
 * `SandboxedProcessService*` for Blink/V8 Renderers). Running those Services in-process inside
 * `:vpX` fails with:
 *   - `IllegalStateException: Trying to change the LibraryProcessType from 1 to 2`
 *   - `RuntimeException: Illegal child process reuse.`
 *
 * This bridge assigns each child bind a real dedicated OS process (`VirtualChildService0..7` in
 * `:vc0..:vc7`), bootstraps the guest APK in lightweight child-process mode (no ContentProviders,
 * authentic `:privileged_processN` / `:sandboxed_processN` process name so Chromium skips browser
 * UI init), runs the guest child Service natively, returns its genuine `IChildProcessService`
 * `IBinder` directly over kernel Binder, and tears down `:vcN` on unbind so subsequent binds
 * always receive a fresh Linux process.
 */
object VirtualChildProcessClient {
    const val CHILD_SLOT_COUNT = 8

    const val EXTRA_CHILD_SVC_CLASS = "paradox.vchild.SVC_CLASS"
    const val EXTRA_CHILD_PROCESS_NAME = "paradox.vchild.PROCESS_NAME"
    const val EXTRA_CHILD_TARGET_INTENT = "paradox.vchild.TARGET_INTENT"

    private data class BoundChild(
        val slot: Int,
        val targetComp: ComponentName,
        val realConn: ServiceConnection,
        val guestSvcConn: Any?,
        val boundAtMs: Long,
    )

    private val slotLock = Any()
    private val slotInUse = BooleanArray(CHILD_SLOT_COUNT)
    private val slotCooldownUntilMs = LongArray(CHILD_SLOT_COUNT)
    private var lastAllocatedSlot = -1
    private val boundByGuestConn = ConcurrentHashMap<Int, BoundChild>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Pure JVM-testable classifier: returns true when a guest `<service>` MUST run in a separate
     * OS child process (`:vc0..:vc7`) instead of in-process inside `:vpX`.
     */
    internal fun requiresSeparateProcess(
        guestMainProcess: String,
        serviceName: String,
        serviceProcess: String?,
        serviceFlags: Int,
    ): Boolean {
        if ((serviceFlags and ServiceInfo.FLAG_ISOLATED_PROCESS) != 0) return true
        val svcProc = serviceProcess?.trim().orEmpty()
        val lowName = serviceName.lowercase()
        val lowProc = svcProc.lowercase()
        if (lowName.contains("privilegedprocessservice") ||
            lowName.contains("sandboxedprocessservice") ||
            lowName.contains("childprocessservice")
        ) {
            return true
        }
        if (svcProc.isNotEmpty() && svcProc != guestMainProcess && svcProc.contains(':')) {
            if (lowProc.contains(":privileged_process") ||
                lowProc.contains(":sandboxed_process") ||
                lowProc.contains(":gpu_process") ||
                lowProc.contains(":renderer")
            ) {
                return true
            }
        }
        return false
    }

    fun requiresSeparateProcess(guest: VirtualSpaceRuntime.LoadedGuestApp, si: ServiceInfo): Boolean {
        val mainProc = guest.applicationInfo.processName?.takeIf { it.isNotBlank() } ?: guest.packageName
        return requiresSeparateProcess(mainProc, si.name.orEmpty(), si.processName, si.flags)
    }

    /**
     * Pure JVM-testable round-robin slot allocator avoiding active or cooling-down child slots.
     */
    internal fun pickFreeChildSlot(
        inUse: BooleanArray,
        cooldownUntilMs: LongArray,
        nowMs: Long,
        lastSlot: Int,
    ): Int {
        val n = inUse.size
        // Pass 1: completely free and past kill cooldown
        for (offset in 1..n) {
            val idx = (lastSlot + offset).mod(n)
            if (!inUse[idx] && nowMs >= cooldownUntilMs[idx]) return idx
        }
        // Pass 2: free even if cooling down (pick earliest cooldown)
        var bestFree = -1
        var bestCool = Long.MAX_VALUE
        for (i in 0 until n) {
            if (!inUse[i] && cooldownUntilMs[i] < bestCool) {
                bestCool = cooldownUntilMs[i]
                bestFree = i
            }
        }
        if (bestFree >= 0) return bestFree
        // Pass 3: all slots busy — round-robin fallback
        return (lastSlot + 1).mod(n)
    }

    fun serviceClassForSlot(slot: Int): Class<out Service> = when (slot.mod(CHILD_SLOT_COUNT)) {
        0 -> VirtualChildService0::class.java
        1 -> VirtualChildService1::class.java
        2 -> VirtualChildService2::class.java
        3 -> VirtualChildService3::class.java
        4 -> VirtualChildService4::class.java
        5 -> VirtualChildService5::class.java
        6 -> VirtualChildService6::class.java
        else -> VirtualChildService7::class.java
    }

    private fun connKey(svcConn: Any): Int = System.identityHashCode(svcConn)

    fun isTrackedChildConnection(svcConn: Any?): Boolean {
        if (svcConn == null) return false
        return boundByGuestConn.containsKey(connKey(svcConn))
    }

    fun bindChildService(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        svcInfo: ServiceInfo,
        originalIntent: Intent,
        svcConn: Any?,
    ): Int {
        val appCtx = hostContext.applicationContext
        val slot = synchronized(slotLock) {
            val chosen = pickFreeChildSlot(slotInUse, slotCooldownUntilMs, System.currentTimeMillis(), lastAllocatedSlot)
            slotInUse[chosen] = true
            lastAllocatedSlot = chosen
            chosen
        }

        val targetComp = ComponentName(guest.packageName, svcInfo.name)
        val childProcName = svcInfo.processName?.takeIf { it.isNotBlank() && it != guest.packageName }
            ?: "${guest.packageName}:child_process$slot"

        val innerIntent = Intent(originalIntent).apply {
            component = targetComp
        }
        val wrapperIntent = Intent(appCtx, serviceClassForSlot(slot)).apply {
            putExtra(VirtualSpaceRuntime.EXTRA_VM_ID, guest.vmId)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG, guest.packageName)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL, guest.label)
            putExtra(VirtualSpaceRuntime.EXTRA_APK_PATH, guest.apkPath)
            putExtra(VirtualSpaceRuntime.EXTRA_SPLIT_PATHS, guest.splitPaths)
            putExtra(VirtualSpaceRuntime.EXTRA_LIB_DIR, guest.libDir)
            putExtra(VirtualSpaceRuntime.EXTRA_DATA_DIR, guest.dataDir)
            putExtra(EXTRA_CHILD_SVC_CLASS, svcInfo.name)
            putExtra(EXTRA_CHILD_PROCESS_NAME, childProcName)
            putExtra(EXTRA_CHILD_TARGET_INTENT, innerIntent)
        }

        val key = svcConn?.let { connKey(it) } ?: -1
        val realConn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                VirtualSpaceDebugger.log(
                    "VCHILD",
                    "Connected :vc$slot -> ${svcInfo.name} (proc=$childProcName, binder=${service != null})",
                    appCtx,
                )
                if (svcConn != null && service != null) {
                    deliverConnected(svcConn, targetComp, service, dead = false)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                VirtualSpaceDebugger.log("VCHILD", "Disconnected :vc$slot (${svcInfo.name})", appCtx)
                releaseSlot(slot, key)
                if (svcConn != null) {
                    deliverConnected(svcConn, targetComp, null, dead = true)
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                VirtualSpaceDebugger.warn("VCHILD", "BindingDied :vc$slot (${svcInfo.name})", appCtx)
                releaseSlot(slot, key)
                if (svcConn != null) {
                    deliverConnected(svcConn, targetComp, null, dead = true)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                VirtualSpaceDebugger.warn("VCHILD", "NullBinding :vc$slot (${svcInfo.name})", appCtx)
                releaseSlot(slot, key)
                if (svcConn != null) {
                    deliverConnected(svcConn, targetComp, null, dead = true)
                }
            }
        }

        if (key != -1) {
            boundByGuestConn[key] = BoundChild(
                slot = slot,
                targetComp = targetComp,
                realConn = realConn,
                guestSvcConn = svcConn,
                boundAtMs = System.currentTimeMillis(),
            )
        }

        val bound = runCatching {
            appCtx.bindService(
                wrapperIntent,
                realConn,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("VCHILD", "bindService(:vc$slot -> ${svcInfo.name}) failed: ${err.message}", appCtx)
            releaseSlot(slot, key)
        }.getOrDefault(false)

        if (!bound) {
            releaseSlot(slot, key)
            return 0
        }
        VirtualSpaceDebugger.log("VCHILD", "Spawning :vc$slot for ${svcInfo.name} ($childProcName)", appCtx)
        return 1
    }

    fun unbindChildService(hostContext: Context, svcConn: Any?): Boolean {
        if (svcConn == null) return false
        val key = connKey(svcConn)
        val entry = boundByGuestConn.remove(key) ?: return false
        runCatching { hostContext.applicationContext.unbindService(entry.realConn) }
        releaseSlot(entry.slot, key)
        VirtualSpaceDebugger.log("VCHILD", "Unbound :vc${entry.slot} (${entry.targetComp.className})", hostContext)
        return true
    }

    private fun releaseSlot(slot: Int, connKey: Int) {
        if (connKey != -1) boundByGuestConn.remove(connKey)
        synchronized(slotLock) {
            if (slot in 0 until CHILD_SLOT_COUNT) {
                slotInUse[slot] = false
                slotCooldownUntilMs[slot] = System.currentTimeMillis() + 600L
            }
        }
    }

    private fun deliverConnected(serviceConn: Any, comp: ComponentName, binder: IBinder?, dead: Boolean) {
        mainHandler.post {
            runCatching {
                val m3 = VirtualSpaceReflect.findMethod(
                    serviceConn.javaClass,
                    "connected",
                    ComponentName::class.java,
                    IBinder::class.java,
                    Boolean::class.javaPrimitiveType!!,
                )
                if (m3 != null) {
                    VirtualSpaceReflect.invoke(serviceConn, m3, comp, binder, dead)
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
        }
    }
}

/**
 * Base Android Service executed inside isolated OS child processes `:vc0..:vc7`.
 * Hosts a single Chromium / isolated guest child Service per OS process lifetime, then exits
 * cleanly on unbind so the next bind receives a 100% fresh OS process.
 */
abstract class BaseVirtualChildService : Service() {
    protected abstract val childSlot: Int

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostedService: Service? = null
    private var hostedTargetIntent: Intent? = null
    private val bindCount = AtomicInteger(0)

    @Suppress("DEPRECATION")
    override fun onBind(intent: Intent?): IBinder? {
        if (intent == null) return null
        val vmId = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_VM_ID).orEmpty()
        val guestPkg = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG).orEmpty()
        val guestLabel = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL).orEmpty().ifBlank { guestPkg }
        val apkPath = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_APK_PATH).orEmpty()
        val splitPaths = intent.getStringArrayExtra(VirtualSpaceRuntime.EXTRA_SPLIT_PATHS) ?: emptyArray()
        val libDir = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_LIB_DIR).orEmpty()
        val dataDir = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_DATA_DIR).orEmpty()
        val svcClass = intent.getStringExtra(VirtualChildProcessClient.EXTRA_CHILD_SVC_CLASS).orEmpty()
        val childProcName = intent.getStringExtra(VirtualChildProcessClient.EXTRA_CHILD_PROCESS_NAME).orEmpty()
            .ifBlank { "$guestPkg:child_process$childSlot" }
        val targetIntent: Intent = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(VirtualChildProcessClient.EXTRA_CHILD_TARGET_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(VirtualChildProcessClient.EXTRA_CHILD_TARGET_INTENT)
        } ?: Intent().apply { component = ComponentName(guestPkg, svcClass) }

        if (guestPkg.isBlank() || apkPath.isBlank() || svcClass.isBlank()) {
            VirtualSpaceDebugger.warn("VCHILD", ":vc$childSlot missing bind metadata (pkg=$guestPkg svc=$svcClass)", applicationContext)
            return null
        }

        VirtualSpaceDebugger.log("VCHILD", ":vc$childSlot onBind bootstrapping $guestPkg/$svcClass as $childProcName", applicationContext)

        val guest = runCatching {
            VirtualSpaceRuntime.bootstrapChildGuestForService(
                hostContext = applicationContext,
                vmId = vmId,
                guestPkg = guestPkg,
                guestLabel = guestLabel,
                apkPath = apkPath,
                splitPaths = splitPaths,
                libDirPath = libDir,
                dataDirPath = dataDir,
                childProcessName = childProcName,
                childSlot = childSlot,
            )
        }.onFailure { err ->
            val root = VirtualSpaceDebugger.rootCause(err)
            VirtualSpaceDebugger.warn("VCHILD", ":vc$childSlot bootstrap failed for $guestPkg: ${root.javaClass.simpleName}: ${root.message}", applicationContext)
        }.getOrNull() ?: return null

        targetIntent.component = ComponentName(guest.packageName, svcClass)
        targetIntent.setExtrasClassLoader(guest.classLoader)

        val pair = VirtualSpaceRuntime.createAndBindChildServiceOnMain(
            hostContext = applicationContext,
            guest = guest,
            className = svcClass,
            targetIntent = targetIntent,
        ) ?: return null

        hostedService = pair.first
        hostedTargetIntent = targetIntent
        bindCount.incrementAndGet()
        VirtualSpaceDebugger.log(
            "VCHILD",
            ":vc$childSlot serving $svcClass (pid=${Process.myPid()}, binder=${pair.second != null})",
            applicationContext,
        )
        return pair.second
    }

    override fun onUnbind(intent: Intent?): Boolean {
        runCatching {
            hostedTargetIntent?.let { hostedService?.onUnbind(it) }
        }
        runCatching {
            hostedService?.onDestroy()
        }
        hostedService = null
        hostedTargetIntent = null
        // Exit this OS process cleanly so Chromium's ChildProcessService.sCreateCalled and
        // LibraryLoader.sLibraryProcessType start 100% fresh on the next bind to :vc$childSlot!
        mainHandler.postDelayed({
            Process.killProcess(Process.myPid())
        }, 200L)
        return false
    }

    override fun onDestroy() {
        runCatching { hostedService?.onDestroy() }
        hostedService = null
        super.onDestroy()
        mainHandler.postDelayed({
            Process.killProcess(Process.myPid())
        }, 150L)
    }
}

class VirtualChildService0 : BaseVirtualChildService() { override val childSlot = 0 }
class VirtualChildService1 : BaseVirtualChildService() { override val childSlot = 1 }
class VirtualChildService2 : BaseVirtualChildService() { override val childSlot = 2 }
class VirtualChildService3 : BaseVirtualChildService() { override val childSlot = 3 }
class VirtualChildService4 : BaseVirtualChildService() { override val childSlot = 4 }
class VirtualChildService5 : BaseVirtualChildService() { override val childSlot = 5 }
class VirtualChildService6 : BaseVirtualChildService() { override val childSlot = 6 }
class VirtualChildService7 : BaseVirtualChildService() { override val childSlot = 7 }
