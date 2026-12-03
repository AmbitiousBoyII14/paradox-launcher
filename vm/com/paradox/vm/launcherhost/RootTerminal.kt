/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * Terminal backend. Every command goes through the engine's own execShell, so what you see is what a
 * guest sees — not a summary and not a mock.
 */
package com.paradox.vm.launcherhost

import android.content.Context
import com.paradox.vm.engine.ParadoxVmEngine
import com.paradox.vm.engine.VmInstance
import com.paradox.vm.vspace.VirtualSpaceDebugger
import java.io.File

object RootTerminal {

    private const val VM_ID = "vm_main"
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun initialTranscript(): String {
        val ctx = appContext ?: return "Paradox VM terminal\n"
        val rootfs = LauncherProvisioner.rootfs(ctx)
        val booted = LauncherProvisioner.isBooted(ctx)
        return buildString {
            append("Paradox VM terminal\n")
            append("vm      : ").append(VM_ID).append('\n')
            append("rootfs  : ").append(rootfs.absolutePath).append('\n')
            append("booted  : ").append(booted).append('\n')
            if (!booted) append("(tap Boot on the Root page first)\n")
            append('\n')
        }
    }

    fun run(command: String): String {
        val ctx = appContext ?: return "terminal not attached to a context"
        val engine = ParadoxVmEngine(ctx)
        val vm = VmInstance(id = VM_ID, name = "Paradox VM")
        val entry = runCatching {
            kotlinx.coroutines.runBlocking { engine.execShell(vm, command) }
        }.getOrElse { err ->
            VirtualSpaceDebugger.warn(
                "LAUNCHER_ROOT",
                "terminal command failed: " + command + " -> " + err.javaClass.simpleName + ": " + err.message,
                ctx,
            )
            return "error: " + (err.message ?: err.javaClass.simpleName)
        }
        VirtualSpaceDebugger.log(
            "LAUNCHER_ROOT",
            "terminal: " + command + " (exit " + entry.exitCode + ")",
            ctx,
        )
        val body = entry.output.trim()
        return if (entry.exitCode == 0) {
            body
        } else {
            body + "\n[exit " + entry.exitCode + "]"
        }
    }

    /** Used by the Root page to show whether the rootfs has a shell at all. */
    fun shellPresent(context: Context): Boolean {
        val rootfs = LauncherProvisioner.rootfs(context)
        return File(rootfs, "bin/sh").isFile || File(rootfs, "bin/busybox").isFile
    }
}
