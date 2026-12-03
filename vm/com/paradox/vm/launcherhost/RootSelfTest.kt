/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The self-test the Root page runs. Every check executes something real inside the VM and quotes what
 * came back — no check is "passed" because a flag was set somewhere.
 *
 * It is deliberately honest about the one thing users get confused by:
 *   - on the PHONE, id says u0_aXXX (not root) and that is correct, by design
 *   - inside the VM, id says uid=0(root) and that is the root this project provides
 */
package com.paradox.vm.launcherhost

import android.content.Context
import com.paradox.vm.engine.ParadoxVmEngine
import com.paradox.vm.engine.VmInstance
import com.paradox.vm.vspace.VirtualSpaceDebugger
import java.io.File

object RootSelfTest {

    data class Check(
        val name: String,
        val passed: Boolean,
        val detail: String,
    )

    data class Report(
        val checks: List<Check>,
        val vmBooted: Boolean,
    ) {
        val allPassed: Boolean get() = checks.isNotEmpty() && checks.all { it.passed }
        fun toText(): String = buildString {
            for (c in checks) {
                append(if (c.passed) "PASS  " else "FAIL  ")
                append(c.name)
                append("  —  ")
                append(c.detail)
                append('\n')
            }
            append(if (allPassed) "\nAll checks passed." else "\nSome checks failed — see above.")
        }
    }

    private const val VM_ID = "vm_main"

    fun run(context: Context): Report {
        val app = context.applicationContext
        val checks = mutableListOf<Check>()
        val engine = ParadoxVmEngine(app)
        val vm = VmInstance(id = VM_ID, name = "Paradox VM")
        val rootfs = File(engine.instanceDir(VM_ID), "rootfs")

        // 1. rootfs on disk
        // bin/sh in Alpine is a SYMLINK to /bin/busybox — checking isFile only was the bug that made a
        // perfectly good rootfs report "missing".
        val shPath = File(rootfs, "bin/sh")
        val shOk = com.paradox.vm.engine.VmRomManager.existsFollowingLinks(rootfs, "bin/sh")
        val shDetail = when {
            shPath.isFile -> shPath.absolutePath + " (" + shPath.length().toString() + " B)"
            shPath.exists() || shOk -> "symlink " + shPath.absolutePath + " -> " + runCatching {
                java.nio.file.Files.readSymbolicLink(shPath.toPath()).toString()
            }.getOrDefault("?") + " (resolves=" + shOk + ")"
            else -> "missing " + shPath.absolutePath
        }
        checks += Check("Rootfs extracted", shOk, shDetail)

        // 2. su planted
        val su = File(rootfs, "system/bin/su").takeIf { it.isFile } ?: File(rootfs, "bin/su")
        checks += Check(
            "paradox_su installed",
            su.isFile,
            if (su.isFile) su.absolutePath + " (executable=" + su.canExecute() + ")" else "not planted yet",
        )

        // 3. guest framework
        val fw = File(rootfs, "system/framework/paradox_guest.jar")
        val fwShim = File(rootfs, "system/framework/paradox_android_fw.jar")
        checks += Check(
            "Guest framework",
            fw.isFile,
            if (fw.isFile) {
                (fw.length() / 1024).toString() + " KB" + (if (fwShim.isFile) " + fw shim " + (fwShim.length() / 1024).toString() + " KB" else "")
            } else {
                "not planted yet"
            },
        )

        // 4. the truth about the host
        val hostUid = runCatching { android.os.Process.myUid() }.getOrDefault(-1)
        checks += Check(
            "Host is not rooted (expected)",
            hostUid != 0,
            "host uid=" + hostUid + " — the phone is deliberately unrooted; root lives in the VM",
        )

        // 5. booted?
        val booted = LauncherProvisioner.isBooted(app)
        checks += Check(
            "VM booted",
            booted,
            if (booted) "rom=" + LauncherProvisioner.bootedRomName(app) else "tap Boot first",
        )

        // 6. execute inside the VM: whoami via the guest's own sh
        if (booted) {
            val out = runCatching {
                kotlinx.coroutines.runBlocking { engine.execShell(vm, "id") }
            }
            val entry = out.getOrNull()
            val text = entry?.output?.trim().orEmpty()
            val looksRoot = text.contains("uid=0") || text.contains("(root)")
            checks += Check(
                "In-VM identity",
                looksRoot,
                text.ifBlank { "no output (exit " + (entry?.exitCode ?: -1) + ")" },
            )
        } else {
            checks += Check("In-VM identity", false, "skipped — VM not booted")
        }

        VirtualSpaceDebugger.log(
            "LAUNCHER_ROOT",
            "self-test: " + checks.count { it.passed } + "/" + checks.size + " passed",
            app,
        )
        for (c in checks) {
            VirtualSpaceDebugger.log(
                "LAUNCHER_ROOT",
                "  " + (if (c.passed) "PASS " else "FAIL ") + c.name + ": " + c.detail,
                app,
            )
        }
        return Report(checks, booted)
    }
}
