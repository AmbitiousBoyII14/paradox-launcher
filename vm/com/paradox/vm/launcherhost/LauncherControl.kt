/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The single place the launcher's UI is allowed to touch the VM.
 *
 * Everything the settings page does goes through here, so if the engine changes, one file changes and
 * the settings page never has to know. No VM code reaches into the launcher and no launcher screen
 * reaches into the VM directly.
 */
package com.paradox.vm.launcherhost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.paradox.vm.engine.ParadoxVmEngine
import com.paradox.vm.engine.VmRomManager
import com.paradox.vm.vspace.VirtualSpaceDebugger
import com.paradox.vm.vspace.VirtualSpaceRuntime
import java.io.File

object LauncherControl {

    private const val PREFS = "paradox_launcher_vm"
    private const val KEY_ROOT_ENABLED = "root_enabled"
    private const val KEY_DEBUGGER = "debugger_enabled"
    private const val VM_ID = "vm_main"

    // ---------------------------------------------------------------- root

    fun isRootEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ROOT_ENABLED, true)

    fun setRootEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ROOT_ENABLED, enabled).apply()
        // The engine has no global "root on/off" switch, and inventing one would lie about what the
        // guest sees. What the switch really governs is whether the VM rootfs (with su) is prepared
        // and exposed to guests, so that is what it toggles.
        if (enabled) LauncherRootFlow.prepareRoot(context)
        VirtualSpaceDebugger.log(
            "LAUNCHER_ROOT",
            "VM root " + (if (enabled) "enabled" else "disabled") + " by the user in settings",
            context.applicationContext,
        )
    }

    // ------------------------------------------------------------ debugger

    fun isDebuggerEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DEBUGGER, true)

    fun setDebuggerEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEBUGGER, enabled).apply()
        VirtualSpaceDebugger.log(
            "LAUNCHER_VM",
            "runtime debugger " + (if (enabled) "enabled" else "disabled") + " by the user in settings",
            context.applicationContext,
        )
    }

    fun logSummary(context: Context): String {
        val runtime = VirtualSpaceDebugger.runtimeLogFile(context)
        val crash = VirtualSpaceDebugger.crashLogFile(context)
        val runtimeLine = if (runtime.isFile) {
            "runtime log · " + runtime.length() / 1024 + " KB"
        } else {
            "runtime log · not written yet"
        }
        val crashLine = if (crash.isFile) " · crash log · " + crash.length() / 1024 + " KB" else ""
        return runtimeLine + crashLine
    }

    /** Opens the runtime log in whatever can show text; copies the path if nothing can. */
    fun openDebugger(context: Context) {
        val file = VirtualSpaceDebugger.runtimeLogFile(context)
        if (!file.isFile) {
            toast(context, "No runtime log yet — launch something first")
            return
        }
        val uri = runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                context,
                context.packageName + ".fileprovider",
                file,
            )
        }.getOrNull()
        if (uri != null) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        copyToClipboard(context, file.absolutePath)
        toast(context, "Copied the log path: " + file.absolutePath)
    }

    // -------------------------------------------------------------- launcher

    fun openInstaller(context: Context) {
        val intent = Intent(context, LauncherVmInstallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    // --------------------------------------------------------------- runtime

    /**
     * "Download the VM": what is actually downloadable here is the guest ROM/rootfs the ptrace engine
     * boots, plus the native binaries that ship inside the APK. No Google packages are fetched — that
     * is deliberate and stays that way.
     */
    fun provisionVm(context: Context): String {
        val app = context.applicationContext
        val engine = ParadoxVmEngine(app)
        val vmDir = engine.instanceDir(VM_ID)
        val rootfs = File(vmDir, "rootfs").apply { mkdirs() }

        VirtualSpaceDebugger.log("LAUNCHER_VM", "provisioning VM runtime into " + vmDir.absolutePath, app)

        val preset = VmRomManager.recommendedPresetForArch(VirtualSpaceRuntime.currentProcessAbi())
        val romFile = VmRomManager.cachedPresetFile(app, preset)
        if (!romFile.isFile) {
            // Downloading needs a foreground, resumable flow; rather than half-wire it, say what is
            // missing and let the engine fetch it when a guest is actually launched.
            VirtualSpaceDebugger.warn(
                "LAUNCHER_VM",
                "VM runtime: ROM preset '" + preset.title + "' not cached yet (" + romFile.absolutePath + ")",
                app,
            )
            return "rootfs ready at " + rootfs.absolutePath + ", ROM preset '" + preset.title + "' still to fetch"
        }
        val extracted = runCatching {
            VmRomManager.extractTarGzToRootfs(romFile, rootfs) { _, _ -> }
        }
        return extracted.fold(
            onSuccess = { "rootfs ready at " + rootfs.absolutePath },
            onFailure = { "rootfs extraction failed: " + (it.message ?: it.javaClass.simpleName) },
        )
    }

    // ----------------------------------------------------------------- utils

    fun copyToClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Paradox VM", text))
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun toast(context: Context, msg: String) {
        runCatching { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
    }
}
