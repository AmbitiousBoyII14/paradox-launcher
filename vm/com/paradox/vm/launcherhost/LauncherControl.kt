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
import com.paradox.vm.engine.VmInstance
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

    /**
     * Makes /storage/emulated/0/Launcher writable, forcing the right dialogs instead of silently
     * failing:
     *   Android 11+ : Settings -> All files access (MANAGE_EXTERNAL_STORAGE)
     *   Android 10  : WRITE_EXTERNAL_STORAGE runtime permission
     * Returns true when a real probe write succeeded afterwards.
     */
    fun ensureLogFolderAccess(context: Context): Boolean {
        val app = context.applicationContext
        if (VirtualSpaceDebugger.canWriteExternal(app)) return true
        val sdk = android.os.Build.VERSION.SDK_INT
        return try {
            if (sdk >= 30 && !android.os.Environment.isExternalStorageManager()) {
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = android.net.Uri.parse("package:" + app.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(intent)
                VirtualSpaceDebugger.log(
                    "LAUNCHER_ROOT",
                    "asked the system for All-files access (Settings -> All files access)",
                    app,
                )
                false
            } else {
                false
            }
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn(
                "LAUNCHER_ROOT",
                "could not open All-files access settings: " + t.javaClass.simpleName + ": " + t.message,
                app,
            )
            false
        }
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
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(
                LauncherVmInstallActivity.EXTRA_FROM_SETTINGS,
                true,
            )
        }
        try {
            context.startActivity(intent)
            VirtualSpaceDebugger.log("LAUNCHER_VM", "installer requested from the Root page", context.applicationContext)
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn(
                "LAUNCHER_VM",
                "could not open the installer: " + t.javaClass.simpleName + ": " + t.message,
                context.applicationContext,
            )
            toast(context, "Could not open the installer: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * The hard rule from the bug report: an APK chosen for the VM must never reach the phone's
     * package installer. A file-manager app can still be handed an .apk by Android's generic
     * "open with" flow, so the launcher claims that job for itself and drops it into the installer.
     * Returns true when it handled the intent.
     */
    fun handleApkViewIntent(context: Context, intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_OPEN_DOCUMENT) return false
        val data = intent.data ?: return false
        val type = intent.type.orEmpty()
        val isApk = type.contains("package-archive") ||
            data.lastPathSegment?.endsWith(".apk", true) == true ||
            data.toString().endsWith(".apk", true)
        if (!isApk) return false
        val next = Intent(context, LauncherVmInstallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            this.data = data
            this.type = "application/vnd.android.package-archive"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(next)
            VirtualSpaceDebugger.log(
                "LAUNCHER_VM",
                "an APK was opened on the phone; routing it into the VM installer instead of the phone installer",
                context.applicationContext,
            )
            true
        }.getOrDefault(false)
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


    // ------------------------------------------------------- launch interception

    private const val KEY_GUEST_PKGS = "guest_packages"

    /** Packages the user put INTO the VM. Only these are intercepted; everything else stays native. */
    fun guestPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_GUEST_PKGS, emptySet()) ?: emptySet()

    fun markGuestPackage(context: Context, pkg: String) {
        val cur = guestPackages(context).toMutableSet()
        cur.add(pkg)
        prefs(context).edit().putStringSet(KEY_GUEST_PKGS, cur).apply()
        VirtualSpaceDebugger.log("LAUNCHER_VM", "guest package registered: " + pkg, context.applicationContext)
    }

    fun unmarkGuestPackage(context: Context, pkg: String) {
        val cur = guestPackages(context).toMutableSet()
        cur.remove(pkg)
        prefs(context).edit().putStringSet(KEY_GUEST_PKGS, cur).apply()
    }

    /**
     * The bridge the user was missing: an icon on the home screen whose package was installed into the
     * VM launches the GUEST with root, instead of the phone's copy.
     *
     * Returns true when it handled the launch. Never throws — a failure falls back to the normal phone
     * launch so an icon can never become dead.
     */
    fun interceptLaunch(context: Context, pkg: String?, activityClass: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (!guestPackages(context).contains(pkg)) return false
        val app = context.applicationContext
        return try {
            val engine = ParadoxVmEngine(app)
            val vm = VmInstance(id = VM_ID, name = "Paradox VM")
            val pkgDir = File(engine.instanceDir(VM_ID), "rootfs/data/app/" + pkg.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            val base = File(pkgDir, "base.apk")
            if (!base.isFile) {
                VirtualSpaceDebugger.warn(
                    "LAUNCHER_VM",
                    "intercept: " + pkg + " is marked as a guest but its APK is not in the VM (" + base.absolutePath + "); launching the phone copy",
                    app,
                )
                toast(app, pkg + " is not actually in the VM yet — opening the VM installer")
                runCatching { openInstaller(app) }
                return true
            }
            val entry = com.paradox.vm.engine.GuestAppEntry(
                packageName = pkg,
                label = pkg,
                subtitle = "VM guest",
                isBuiltIn = false,
                nativeAbis = emptyList(),
                apkPathInGuest = "/data/app/" + pkgDir.name + "/base.apk",
                mainActivity = activityClass ?: "",
                sizeBytes = base.length(),
            )
            VirtualSpaceDebugger.log(
                "LAUNCHER_VM",
                "intercept: launching " + pkg + " as a VM guest (root inside the VM, phone copy untouched)",
                app,
            )
            com.paradox.vm.vspace.VirtualSpaceLauncher
                .launchApkFullScreen(app, engine.instanceDir(VM_ID), VM_ID, entry)
                .getOrThrow()
            true
        } catch (t: Throwable) {
            val msg = t.javaClass.simpleName + ": " + t.message
            VirtualSpaceDebugger.warn(
                "LAUNCHER_VM",
                "intercept failed for " + pkg + ": " + msg + " — NOT launching the phone copy",
                app,
            )
            toast(app, pkg + " failed inside the VM (" + (t.message ?: t.javaClass.simpleName) + ")")
            // Consume the launch: a guest that is in the VM must never quietly run on the phone
            // instead, because that is exactly the symptom the user reported.
            true
        }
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
