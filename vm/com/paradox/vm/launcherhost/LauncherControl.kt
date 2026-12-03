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

    /** One-line status for the Root page, built from what is actually on disk. */
    fun rootStatusLine(context: Context): String {
        val rootfs = LauncherProvisioner.rootfs(context)
        val sh = rootfs.resolve("bin/sh").isFile
        val su = rootfs.resolve("system/bin/su").isFile || rootfs.resolve("bin/su").isFile
        val fw = rootfs.resolve("system/framework/paradox_guest.jar").isFile
        val booted = LauncherProvisioner.isBooted(context)
        return buildList {
            add(if (sh) "rootfs ready" else "rootfs missing")
            add(if (su) "su present" else "su missing")
            add(if (fw) "guest framework ok" else "guest framework missing")
            add(if (booted) "booted" else "not booted")
        }.joinToString(" · ")
    }

    fun rootStatusDetail(context: Context): String {
        val rootfs = LauncherProvisioner.rootfs(context)
        return buildString {
            append("rootfs: ").append(rootfs.absolutePath).append('\n')
            append("bin/sh: ").append(rootfs.resolve("bin/sh").isFile).append('\n')
            append("su: ").append(rootfs.resolve("system/bin/su").isFile).append('\n')
            append("framework: ").append(rootfs.resolve("system/framework/paradox_guest.jar").isFile).append('\n')
            append("booted: ").append(LauncherProvisioner.isBooted(context)).append('\n')
            append("rom: ").append(LauncherProvisioner.bootedRomName(context)).append('\n')
            append(LauncherRootFlow.describe(context))
        }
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
            "runtime log · " + (runtime.length() / 1024).toString() + " KB"
        } else {
            "runtime log · not written yet"
        }
        val crashLine = if (crash.isFile) " · crash log · " + (crash.length() / 1024).toString() + " KB" else ""
        return runtimeLine + crashLine
    }

    /**
     * Writes every log the VM has into /storage/emulated/0/Launcher/paradox_logs_<stamp>.txt and returns
     * the file, so it can be found with any file manager instead of hunting /data/user/0.
     */
    fun exportLogs(context: Context): File? = VirtualSpaceDebugger.exportBundle(context)

    /**
     * Full log as one string, newest sections last. This is what "copy to clipboard" hands over — the
     * guest-process lines too, not just the public file.
     */
    fun logText(context: Context, maxChars: Int = 400_000): String {
        val app = context.applicationContext
        val sb = StringBuilder()
        val dirs = listOfNotNull(
            VirtualSpaceDebugger.externalLogsDir(app),
            VirtualSpaceDebugger.privateLogsDir(app),
        )
        for (dir in dirs) {
            dir.listFiles()?.filter { it.isFile && it.extension == "txt" }
                ?.sortedBy { it.name }
                ?.forEach { f ->
                    sb.append("===== ").append(f.absolutePath).append(" =====\n")
                    runCatching { sb.append(f.readText()) }
                    sb.append('\n')
                }
        }
        return if (sb.length <= maxChars) sb.toString() else sb.substring(sb.length - maxChars)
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
    fun provisionVm(context: Context, onProgress: ((LauncherProvisioner.Progress) -> Unit)? = null): String {
        val result = LauncherProvisioner.provisionAndBoot(context) { p -> onProgress?.invoke(p) }
        return result.getOrElse { "failed: " + (it.message ?: it.javaClass.simpleName) }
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
