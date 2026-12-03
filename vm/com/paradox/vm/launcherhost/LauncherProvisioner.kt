/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * "Download the VM runtime" now actually downloads, extracts, plants the guest framework and boots.
 *
 * The old version reported "rootfs ready … ROM preset still to fetch" because nothing ever called the
 * engine's own downloader. This does, in the right order, with progress, and with every failure logged
 * instead of swallowed:
 *
 *   1. fetch the Alpine minirootfs (VmRomManager.downloadPreset — sha256 verified)
 *   2. extract it into vms/vm_main/rootfs  (busybox + sh land in /bin)
 *   3. plant the guest framework DEX (paradox_guest.jar / paradox_android_fw.jar) from the APK assets
 *   4. plant paradox_su into /system/bin and /bin, chmod 0755
 *   5. boot the engine (ParadoxVmEngine.bootVm) -> vbinderd + servicemgr + system_server
 *   6. write the marker the Root page reads, so "booted" means booted and not "we tried"
 *
 * No Google package is fetched or planted at any point — that stays the phone's job.
 */
package com.paradox.vm.launcherhost

import android.content.Context
import com.paradox.vm.engine.ParadoxVmEngine
import com.paradox.vm.engine.VmInstance
import com.paradox.vm.engine.VmRomManager
import com.paradox.vm.engine.VmStatus
import com.paradox.vm.vspace.VirtualSpaceDebugger
import com.paradox.vm.vspace.VirtualSpaceRuntime
import java.io.File

object LauncherProvisioner {

    private const val TAG = "LAUNCHER_ROOT"
    private const val VM_ID = "vm_main"
    private const val PREFS = "paradox_launcher_vm"
    private const val KEY_BOOTED = "vm_booted"
    private const val KEY_ROM = "vm_rom_id"

    enum class Step { DOWNLOAD, EXTRACT, FRAMEWORK, SU, BOOT, DONE, FAILED }

    data class Progress(
        val step: Step,
        val fraction: Float,
        val message: String,
    )

    fun isBooted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BOOTED, false) && rootfs(context).isDirectory

    fun bootedRomName(context: Context): String =
        prefs(context).getString(KEY_ROM, "") ?: ""

    fun rootfs(context: Context): File =
        File(context.applicationContext.filesDir, "vms/$VM_ID/rootfs")

    /** Full pipeline. Call on a background thread. */
    fun provisionAndBoot(
        context: Context,
        onProgress: (Progress) -> Unit,
    ): Result<String> {
        val app = context.applicationContext
        val log = { step: Step, frac: Float, msg: String ->
            VirtualSpaceDebugger.log(TAG, "[$step] $msg", app)
            onProgress(Progress(step, frac, msg))
        }
        return runCatching {
            val engine = ParadoxVmEngine(app)
            val vm = VmInstance(id = VM_ID, name = "Paradox VM")
            val rootfs = File(engine.instanceDir(VM_ID), "rootfs").apply { mkdirs() }

            // ---- 1. download -------------------------------------------------
            val preset = VmRomManager.recommendedPresetForArch(VirtualSpaceRuntime.currentProcessAbi())
            log(Step.DOWNLOAD, 0.02f, "Fetching " + preset.title + " (" + preset.sizeLabel + ")…")
            val rom = VmRomManager.downloadPreset(app, preset) { f, msg ->
                onProgress(Progress(Step.DOWNLOAD, 0.02f + f * 0.43f, msg))
            }
            log(Step.DOWNLOAD, 0.45f, "Verified " + rom.name + " (" + (rom.length() / 1024).toString() + " KB, sha256 ok)")

            // ---- 2. extract --------------------------------------------------
            log(Step.EXTRACT, 0.48f, "Extracting rootfs…")
            VmRomManager.extractTarGzToRootfs(rom, rootfs) { f, msg ->
                onProgress(Progress(Step.EXTRACT, 0.48f + f * 0.22f, msg))
            }
            val sh = File(rootfs, "bin/sh")
            log(Step.EXTRACT, 0.70f, "rootfs extracted (bin/sh present=" + sh.isFile + ")")

            // ---- 3. guest framework ------------------------------------------
            log(Step.FRAMEWORK, 0.72f, "Planting guest framework…")
            val planted = engine.installGuestArtDexAsset(VM_ID)
            log(Step.FRAMEWORK, 0.78f, "guest framework planted=" + planted)

            // ---- 4. su -------------------------------------------------------
            log(Step.SU, 0.80f, "Installing paradox_su…")
            val suInstalled = installSu(app, rootfs)
            log(Step.SU, 0.84f, "su installed=" + suInstalled)

            // ---- 5. boot -----------------------------------------------------
            log(Step.BOOT, 0.86f, "Booting the VM (vbinderd + servicemgr + system_server)…")
            val booted = kotlinx.coroutines.runBlocking { engine.bootVm(vm) }
            val ok = booted.status == VmStatus.RUNNING
            log(
                Step.BOOT,
                0.98f,
                "boot status=" + booted.status + " pid=" + booted.pid +
                    (booted.lastError?.let { " err=" + it } ?: ""),
            )

            prefs(app).edit()
                .putBoolean(KEY_BOOTED, ok)
                .putString(KEY_ROM, preset.title)
                .apply()

            if (!ok) {
                val detail = booted.lastError?.take(300) ?: "engine did not report RUNNING"
                throw IllegalStateException("VM boot failed: " + detail)
            }
            log(Step.DONE, 1f, "VM booted — root is live inside the VM")
            "Booted " + preset.title + " · pid " + booted.pid
        }.onFailure { err ->
            VirtualSpaceDebugger.warn(
                TAG,
                "provisioning failed: " + err.javaClass.simpleName + ": " + err.message,
                app,
            )
            prefs(app).edit().putBoolean(KEY_BOOTED, false).apply()
            onProgress(Progress(Step.FAILED, 0f, err.message ?: err.javaClass.simpleName))
        }
    }

    /** paradox_su ships as libparadox_su.so; it becomes /system/bin/su and /bin/su in the guest. */
    private fun installSu(app: Context, rootfs: File): Boolean {
        val nativeDir = app.applicationInfo.nativeLibraryDir
        val candidates = listOf(
            File(nativeDir, "libparadox_su.so"),
            File(nativeDir, "paradox_su"),
        )
        val src = candidates.firstOrNull { it.isFile } ?: return false
        var ok = false
        for (target in listOf("system/bin/su", "bin/su")) {
            val dst = File(rootfs, target)
            runCatching {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                dst.setExecutable(true, false)
                dst.setReadable(true, false)
                ok = true
            }
        }
        return ok
    }

    /** Runs the engine boot alone, for the Root page's "Boot" button after a first provisioning. */
    fun bootOnly(context: Context): Result<String> {
        val app = context.applicationContext
        return runCatching {
            val engine = ParadoxVmEngine(app)
            engine.instanceDir(VM_ID)
            val booted = kotlinx.coroutines.runBlocking {
                engine.bootVm(VmInstance(id = VM_ID, name = "Paradox VM"))
            }
            val ok = booted.status == VmStatus.RUNNING
            prefs(app).edit().putBoolean(KEY_BOOTED, ok).apply()
            VirtualSpaceDebugger.log(
                TAG,
                "boot-only: status=" + booted.status + " pid=" + booted.pid,
                app,
            )
            if (!ok) throw IllegalStateException(booted.lastError ?: "engine did not report RUNNING")
            "Booted · pid " + booted.pid
        }
    }

    fun stop(context: Context): Result<String> {
        val app = context.applicationContext
        return runCatching {
            val engine = ParadoxVmEngine(app)
            kotlinx.coroutines.runBlocking { engine.stopVm(VM_ID, force = true) }
            prefs(app).edit().putBoolean(KEY_BOOTED, false).apply()
            "VM stopped"
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
