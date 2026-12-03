/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * Grafted into Paradox Launcher. The launcher process IS the host process in v2's design, so the
 * launcher plays the part ParadoxApplication used to play: it hands VirtualSpaceRuntime a Context and
 * a process name, and it installs the same crash routing so a guest fault cannot take the home screen
 * down without a trace.
 */
package com.paradox.vm.launcherhost

import android.content.Context
import android.os.Process
import com.paradox.vm.vspace.VirtualSpaceRuntime
import com.paradox.vm.vspace.VirtualSpaceDebugger

object LauncherVmHost {

    private const val TAG = "LAUNCHER_VM"

    @Volatile
    private var booted = false

    /** Idempotent. Call from Application.attachBaseContext / onCreate. */
    fun boot(context: Context) {
        if (booted) return
        booted = true
        val app = context.applicationContext ?: context
        val procName = currentProcessName(app)
        try {
            VirtualSpaceRuntime.initProcess(app, procName)
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn(
                TAG,
                "VM runtime refused to boot in the launcher process: " +
                    "${t.javaClass.simpleName}: ${t.message}",
                app,
            )
            return
        }
        installCrashRouting(app, procName)
        LauncherRootFlow.prepareRoot(app)
        VirtualSpaceDebugger.log(
            TAG,
            "Paradox Launcher is now also a VM host (proc=$procName, engine=" +
                "vspace+ptrace, Google=phone-sided/microG, root=VM-simulated)",
            app,
        )
    }

    fun isBooted(): Boolean = booted

    private fun installCrashRouting(app: Context, procName: String) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val root = VirtualSpaceDebugger.rootCause(throwable)
            if (VirtualSpaceRuntime.isVirtualProcess(procName) ||
                VirtualSpaceRuntime.isChildProcess(procName) ||
                VirtualSpaceRuntime.isMicroGHostProcess(procName)
            ) {
                // A guest died. Say which one, then let it die — the home screen must survive.
                VirtualSpaceDebugger.warn(
                    TAG,
                    "guest exception in $procName (${VirtualSpaceRuntime.activeGuest?.packageName}, " +
                        "${thread.name}): ${root.javaClass.simpleName}: ${root.message}",
                    app,
                )
                if (thread.name != "main") return@setDefaultUncaughtExceptionHandler
                if (!VirtualSpaceRuntime.isVirtualProcess(procName)) {
                    Process.killProcess(Process.myPid())
                }
                return@setDefaultUncaughtExceptionHandler
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    fun currentProcessName(context: Context): String {
        val pid = Process.myPid()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val procs = am?.runningAppProcesses
        if (procs != null) {
            for (p in procs) if (p.pid == pid) return p.processName
        }
        return context.packageName
    }
}
