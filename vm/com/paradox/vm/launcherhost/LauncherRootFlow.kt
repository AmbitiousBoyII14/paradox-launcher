/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The root workflow, moved off the VM app's screen and into the launcher's startup.
 *
 * v2 built its root as a *stage the user had to visit*: a screen, a button, a page of detail rows.
 * That is the one thing a home screen must not have. The same work is done here, once, at boot, and
 * the result is cached — so by the time the user opens the dock and launches something, su is already
 * there.
 *
 * What "root" means here, so nobody is surprised later: it is the VM's own simulated root. The VM owns
 * a private rootfs and a private /system tree inside the app's data dir, and `paradox_su` makes the
 * guest believe it is uid 0. No device root is granted, requested or implied, and nothing outside the
 * app's sandbox is touched. That is also why vivo cannot object to it.
 */
package com.paradox.vm.launcherhost

import android.content.Context
import android.os.Build
import com.paradox.vm.vspace.ParadoxNativeIo
import com.paradox.vm.vspace.VirtualSpaceDebugger
import java.io.File

object LauncherRootFlow {

    private const val TAG = "LAUNCHER_ROOT"
    private const val PREFS = "paradox_launcher_vm"
    private const val KEY_ROOTFS_READY = "rootfs_ready"

    data class RootState(
        val rootfsReady: Boolean,
        val nativeIoActive: Boolean,
        val suPresent: Boolean,
        val vmDir: String,
    )

    @Volatile
    var last: RootState? = null
        private set

    /** Runs once per install. Safe to call on every start; it early-outs. */
    fun prepareRoot(context: Context) {
        val app = context.applicationContext ?: context
        val vmDir = File(app.filesDir, "vms/vm_main").apply { mkdirs() }
        val rootfs = File(vmDir, "rootfs")
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (prefs.getBoolean(KEY_ROOTFS_READY, false) && rootfs.isDirectory) {
            last = RootState(
                rootfsReady = true,
                nativeIoActive = true,
                suPresent = suInVm(context),
                vmDir = vmDir.absolutePath,
            )
            VirtualSpaceDebugger.log(TAG, "root already prepared at ${vmDir.absolutePath}", app)
            return
        }

        Thread {
            try {
                buildRootfsLayout(rootfs)
                // Point the native I/O virtualizer at the VM's sdcard: this is what makes guest
                // /storage/emulated/0 reads land in our rootfs instead of the phone's shared storage.
                val sdcard = File(rootfs, "sdcard").apply { mkdirs() }
                // install() returns whether the native GOT/PLT hook took, not a slot count.
                val ioActive = runCatching { ParadoxNativeIo.install(sdcard.absolutePath) }.getOrDefault(false)
                prefs.edit().putBoolean(KEY_ROOTFS_READY, true).apply()
                val suReady = suInVm(app)
                last = RootState(true, ioActive, suReady, vmDir.absolutePath)
                val suText = if (suReady) "present" else "not yet"
                VirtualSpaceDebugger.log(
                    TAG,
                    "root ready: " + vmDir.absolutePath + " (native I/O hooked=" + ioActive +
                        ", su=" + suText + ")",
                    app,
                )
            } catch (t: Throwable) {
                VirtualSpaceDebugger.warn(
                    TAG,
                    "root preparation failed (guests still run, without a VM rootfs): " +
                        "${t.javaClass.simpleName}: ${t.message}",
                    app,
                )
            }
        }.apply { name = "paradox-root-prep"; priority = Thread.MIN_PRIORITY }.start()
    }

    /**
     * The parts of an Android root filesystem a guest actually looks for before it believes it has
     * root: the standard directory skeleton plus the bin/sh entry points. Deliberately small — the
     * guests that need more get it from the app they were installed from, not from us.
     */
    private fun buildRootfsLayout(rootfs: File) {
        val dirs = listOf(
            "bin", "sbin", "etc", "proc", "sys", "dev", "tmp", "data/local/tmp",
            "data/app", "data/data", "data/system", "sdcard", "system/bin", "system/lib64",
            "vendor/lib64", "mnt", "usr/bin", "root",
        )
        for (d in dirs) File(rootfs, d).mkdirs()
        // Mark the ones a guest tests for writability.
        File(rootfs, "tmp").setWritable(true)
        File(rootfs, "data/local/tmp").setWritable(true)
        // /etc/hosts and /etc/passwd: cheap, and some su checks read them.
        File(rootfs, "etc/hosts").apply {
            if (!exists()) writeText("127.0.0.1 localhost\n::1 localhost\n")
        }
        File(rootfs, "etc/passwd").apply {
            if (!exists()) writeText("root:x:0:0:root:/root:/system/bin/sh\nshell:x:2000:2000:shell:/:/system/bin/sh\n")
        }
        if (Build.VERSION.SDK_INT >= 30) {
            // Guests on 11+ often check for a system-as-root layout before trusting `su`.
            File(rootfs, "system/system").mkdirs()
        }
    }

    /** `su` ships as a native binary in the APK; the guest's PATH finds it through the VM's bin dir. */
    fun suInVm(context: Context): Boolean = runCatching {
        val app = context.applicationContext ?: context
        val dir = app.applicationInfo.nativeLibraryDir
        File(dir, "libparadox_su.so").exists() || File(dir, "paradox_su").exists()
    }.getOrDefault(false)

    fun describe(context: Context): String {
        val s = last ?: return "root: not prepared yet"
        return buildString {
            append("root=")
            append(if (s.suPresent) "VM-simulated su present" else "preparing")
            append(" · rootfs=")
            append(if (s.rootfsReady) "ready" else "pending")
            append(" · path=")
            append(s.vmDir)
        }
    }
}
