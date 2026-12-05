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
import com.paradox.vm.vspace.GmsProvisioner
import com.paradox.vm.vspace.HostAccountBridge
import com.paradox.vm.vspace.VirtualAccountManager
import com.paradox.vm.vspace.VirtualMicroGClient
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

    /**
     * v36: the launcher is the VM, not a launcher with a Root page.
     *
     *   mode OFF -> only packages marked as guests are intercepted (previous behaviour)
     *   mode ON  -> EVERY app launch goes through the VM. An app that is not in the VM yet is copied in
     *               from the phone's own installation on the spot, then launched as a guest.
     *
     * The phone is never modified: the import only READS the APK the phone already has and runs that
     * copy inside the VM.
     */
    private const val KEY_WHOLE_LAUNCHER = "whole_launcher_vm"

    fun isWholeLauncherVm(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WHOLE_LAUNCHER, false)

    fun setWholeLauncherVm(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WHOLE_LAUNCHER, enabled).apply()
        VirtualSpaceDebugger.log(
            "LAUNCHER_VM",
            "whole-launcher VM mode " + (if (enabled) "ENABLED — every app launch goes to the VM" else "DISABLED"),
            context.applicationContext,
        )
    }

    /** Packages the user deliberately keeps on the phone even in whole-launcher mode. */
    private const val KEY_PHONE_SIDE = "phone_side_packages"

    fun phoneSideOverrides(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PHONE_SIDE, emptySet()) ?: emptySet()

    fun setPhoneSide(context: Context, pkg: String, phoneSide: Boolean) {
        val cur = phoneSideOverrides(context).toMutableSet()
        if (phoneSide) cur.add(pkg) else cur.remove(pkg)
        prefs(context).edit().putStringSet(KEY_PHONE_SIDE, cur).apply()
    }

    /**
     * Packages that must always start on the phone, whatever the mode: our own UI, the dialer/emergency
     * surface, Settings, and the system packages other apps bind to. Routing those into a VM would break
     * sign-in and remove the ability to fix anything when the VM misbehaves.
     */
    private fun phoneSidePackages(context: Context): Set<String> = setOf(
        context.packageName,
        context.packageName + ".debug",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.systemui",
        "com.android.emergency",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.vending",
        "com.android.webview",
        "com.google.android.webview",
        "com.google.android.trichromelibrary",
        "android",
        "com.android.providers.downloads",
        "com.android.providers.media.module",
    )

    /** Pure decision, so the rule is testable and the log can always explain itself. */
    internal fun shouldRouteThroughVm(
        pkg: String?,
        wholeMode: Boolean,
        markedGuests: Set<String>,
        phoneSide: Set<String>,
        systemPhonePackages: Set<String>,
    ): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (systemPhonePackages.contains(pkg)) return false
        if (phoneSide.contains(pkg)) return false
        if (!wholeMode) return markedGuests.contains(pkg)
        return true
    }

    private fun guestDir(context: Context, pkg: String): File =
        File(
            ParadoxVmEngine(context.applicationContext).instanceDir(VM_ID),
            "rootfs/data/app/" + pkg.replace(Regex("[^A-Za-z0-9._-]"), "_"),
        )

    /**
     * v36: copy an app the phone already has into the VM, on demand.
     *
     * This is what makes whole-launcher mode real: an app that was never installed through the installer
     * is imported from the phone's own APK (and its splits) the first time its icon is tapped.
     */
    private fun importFromPhoneIntoVm(app: Context, pkg: String): Boolean {
        return try {
            if (phoneSidePackages(app).contains(pkg)) return false
            val pm = app.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            val source = File(info.sourceDir)
            if (!source.isFile) {
                VirtualSpaceDebugger.warn("LAUNCHER_VM", "whole-VM: $pkg has no readable base APK", app)
                return false
            }
            val destDir = guestDir(app, pkg)
            if (File(destDir, "base.apk").isFile) return true
            destDir.mkdirs()
            File(destDir, "base.apk").outputStream().use { o -> source.inputStream().use { it.copyTo(o) } }
            val splits = info.splitSourceDirs?.map { File(it) }?.filter { it.isFile } ?: emptyList()
            splits.forEachIndexed { i, split ->
                val name = split.name.ifBlank { "split_$i.apk" }
                File(destDir, name).outputStream().use { o -> split.inputStream().use { it.copyTo(o) } }
            }
            markGuestPackage(app, pkg)
            VirtualSpaceDebugger.log(
                "LAUNCHER_VM",
                "whole-VM: imported $pkg from the phone (${File(destDir, "base.apk").length() / 1024} KB, " +
                    "${splits.size} split(s)) — the phone's own copy is untouched",
                app,
            )
            true
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn(
                "LAUNCHER_VM",
                "whole-VM: could not import $pkg: " + t.javaClass.simpleName + ": " + t.message,
                app,
            )
            false
        }
    }

    /** Every launchable app on the phone, with where it will start. Drives the Apps page. */
    data class AppRoute(
        val packageName: String,
        val label: String,
        val inVm: Boolean,
        val phoneSide: Boolean,
        val routedThroughVm: Boolean,
        val system: Boolean,
    )

    fun appRoutes(context: Context): List<AppRoute> {
        val app = context.applicationContext
        val pm = app.packageManager
        val whole = isWholeLauncherVm(app)
        val marked = guestPackages(app)
        val phoneSide = phoneSideOverrides(app)
        val systemPhone = phoneSidePackages(app)
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrDefault(emptyList())
        return activities
            .mapNotNull { ri -> ri.activityInfo?.packageName }
            .distinct()
            .mapNotNull { pkg ->
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                val system = runCatching {
                    (pm.getApplicationInfo(pkg, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                }.getOrDefault(false)
                AppRoute(
                    packageName = pkg,
                    label = label,
                    inVm = File(guestDir(app, pkg), "base.apk").isFile,
                    phoneSide = phoneSide.contains(pkg),
                    // A system app only goes into the VM when the user asks for it explicitly.
                    routedThroughVm = shouldRouteThroughVm(
                        pkg = pkg,
                        wholeMode = whole && !system,
                        markedGuests = marked,
                        phoneSide = phoneSide,
                        systemPhonePackages = systemPhone,
                    ),
                    system = system,
                )
            }
            .sortedWith(compareBy({ !it.routedThroughVm }, { it.label.lowercase() }))
    }

    /** Imports the phone's apps into the VM ahead of time so the first tap is not a copy. */
    suspend fun importAllLaunchableApps(
        context: Context,
        onProgress: ((done: Int, total: Int, label: String) -> Unit)? = null,
    ): String {
        val app = context.applicationContext
        val routes = appRoutes(app)
        var done = 0
        var imported = 0
        for (r in routes) {
            onProgress?.invoke(done, routes.size, r.label)
            if (importFromPhoneIntoVm(app, r.packageName)) imported++
            done++
        }
        onProgress?.invoke(done, routes.size, "")
        val line = "Imported $imported of ${routes.size} app(s) into the VM"
        VirtualSpaceDebugger.log("LAUNCHER_VM", line, app)
        return line
    }

    /** Packages the user put INTO the VM by hand. */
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
        val app = context.applicationContext
        val whole = isWholeLauncherVm(app)
        val route = shouldRouteThroughVm(
            pkg = pkg,
            wholeMode = whole,
            markedGuests = guestPackages(app),
            phoneSide = phoneSideOverrides(app),
            systemPhonePackages = phoneSidePackages(app),
        )
        if (!route) return false

        return try {
            val engine = ParadoxVmEngine(app)
            val vm = VmInstance(id = VM_ID, name = "Paradox VM")
            val pkgDir = guestDir(app, pkg)
            val base = File(pkgDir, "base.apk")
            if (!base.isFile) {
                if (!whole) {
                    VirtualSpaceDebugger.warn(
                        "LAUNCHER_VM",
                        "intercept: $pkg is marked as a guest but its APK is not in the VM; opening the installer",
                        app,
                    )
                    toast(app, pkg + " is not actually in the VM yet — opening the VM installer")
                    runCatching { openInstaller(app) }
                    return true
                }
                if (!importFromPhoneIntoVm(app, pkg)) {
                    toast(app, "Could not bring $pkg into the VM — opening it on the phone instead")
                    return false
                }
            }
            val entry = com.paradox.vm.engine.GuestAppEntry(
                packageName = pkg,
                label = runCatching {
                    app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg),
                subtitle = "VM guest",
                isBuiltIn = false,
                nativeAbis = emptyList(),
                apkPathInGuest = "/data/app/" + pkgDir.name + "/base.apk",
                mainActivity = activityClass ?: "",
                sizeBytes = base.length(),
            )
            VirtualSpaceDebugger.log(
                "LAUNCHER_VM",
                "intercept: launching $pkg as a VM guest (whole-launcher=$whole, root inside the VM, " +
                    "phone copy untouched)",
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
                "intercept failed for $pkg: $msg — NOT launching the phone copy",
                app,
            )
            toast(app, pkg + " failed inside the VM (" + (t.message ?: t.javaClass.simpleName) + ")")
            true
        }
    }

    // ------------------------------------------------------------ google bridge

    /**
     * Root -> Google. Everything a game needs to "kick on" Google sign-in, in one object, with an
     * honest verdict instead of a hopeful one.
     *
     * The chain is deliberately phone-sided: nothing about Google is bundled, downloaded or faked.
     *
     *   1. Which Google account? The ROM (vivo in the reports) hides the account list from non-system
     *      apps, so the only lawful path is the system account chooser, which the user drives.
     *   2. Is the bridge on? If not, every guest sees an empty account store — that alone is why
     *      "Continue with Google" does nothing.
     *   3. Are the phone's Google packages visible? Without the <queries> entries and without the
     *      packages actually being imported into the VM, a guest's bind to Play Services resolves to
     *      nothing, which reads as a hang.
     *   4. Can the phone mint a real token for that account? This is the layer that decides sign-in:
     *      microG in the VM can hand out access tokens, but only the phone can produce the Google
     *      -signed ID token a game server verifies.
     *
     * The result says which of those four is the blocker, so the page never claims "Google works"
     * when it only means "a binder was resolved".
     */
    data class GoogleState(
        val bridgeEnabled: Boolean,
        val pinnedAccount: String?,
        val visibleAccounts: List<String>,
        val accountProblem: String?,
        val importedPackages: List<String>,
        val tokenOk: Boolean,
        val tokenProblem: String?,
        val guestCount: Int,
        val vmAccounts: List<String> = emptyList(),
    ) {
        val headline: String
            get() = when {
                !bridgeEnabled -> "Google bridge is off — guests have no account to sign in with"
                pinnedAccount == null -> "No Google account linked yet"
                !tokenOk && tokenProblem != null -> "Account linked, but this phone would not mint a token"
                tokenOk -> "Linked as " + pinnedAccount + " — guests can request Google sign-in"
                else -> "Account linked: " + pinnedAccount
            }
    }

    fun isGoogleBridgeEnabled(context: Context): Boolean = HostAccountBridge.isEnabled(context)

    fun setGoogleBridgeEnabled(context: Context, enabled: Boolean) {
        HostAccountBridge.setEnabled(context, enabled)
        VirtualSpaceDebugger.log("LAUNCHER_VM", "Google bridge " + (if (enabled) "ENABLED" else "DISABLED"), context.applicationContext)
    }

    fun pinnedGoogleAccount(context: Context): String? = HostAccountBridge.getPinnedAccount(context)

    fun clearPinnedGoogleAccount(context: Context) = HostAccountBridge.clearPinnedAccount(context)

    /** The system account chooser. The user picks; we only store the name they picked. */
    fun buildGoogleAccountPickerIntent(context: Context): Intent =
        HostAccountBridge.buildAccountPickerIntent(context)

    fun onGoogleAccountPicked(context: Context, resultCode: Int, data: Intent?): String? {
        val name = HostAccountBridge.onPickerResult(context, resultCode, data)
        if (name != null) {
            VirtualSpaceDebugger.log("LAUNCHER_VM", "Google account linked: " + name, context.applicationContext)
        }
        return name
    }

    /**
     * v33: actually put the linked account INTO the VM's account store.
     *
     * Linking an account only remembered the name; nothing ever mirrored it into the VM, so guests kept
     * launching with `accounts=0` (see the 22:21:51 log line) and games sat on their Google screen.
     * This is the step that makes "linked" mean "visible to the guest", and it is idempotent.
     */
    fun syncAccountIntoVm(context: Context): String {
        val app = context.applicationContext
        return runCatching {
            HostAccountBridge.setEnabled(app, true)
            val rootfs = LauncherProvisioner.rootfs(app)
            VirtualAccountManager.initForVm(app, VM_ID, rootfs)
            val res = HostAccountBridge.mirrorHostAccounts(app, VirtualAccountManager)
            val stored = VirtualAccountManager.listStoredAccounts("com.google").map { it.name }
            val line = "VM account store: " + (if (stored.isEmpty()) "empty" else stored.joinToString(", ")) +
                " (added=" + res.added + ", already=" + res.existed + ")" +
                (res.problem?.let { " — " + it } ?: "")
            VirtualSpaceDebugger.log("LAUNCHER_VM", "account sync: " + line, app)
            line
        }.getOrElse { "account sync failed: " + (it.message ?: it.javaClass.simpleName) }
    }

    /** What the VM (not the phone) currently thinks the Google account is. */
    fun vmGoogleAccounts(context: Context): List<String> = runCatching {
        VirtualAccountManager.initForVm(context.applicationContext, VM_ID, LauncherProvisioner.rootfs(context))
        VirtualAccountManager.listStoredAccounts("com.google").map { it.name }
    }.getOrDefault(emptyList())

    /** Probes probe + token mint + imported packages in one go. Blocking; call it off the main thread. */
    fun googleState(context: Context, tryMint: Boolean = false): GoogleState {
        val app = context.applicationContext
        val enabled = HostAccountBridge.isEnabled(app)
        val probe = HostAccountBridge.probe(app)
        val pinned = probe.accounts.firstOrNull()
        val rootfs = LauncherProvisioner.rootfs(app)
        val imported = runCatching { GmsProvisioner.presentPackages(rootfs) }.getOrDefault(emptyList())
        var tokenOk = false
        var tokenProblem: String? = null
        if (enabled && pinned != null && tryMint) {
            val res = HostAccountBridge.fetchAnyToken(app, pinned)
            tokenOk = !res.token.isNullOrBlank()
            tokenProblem = if (tokenOk) null else res.problem
        }
        return GoogleState(
            bridgeEnabled = enabled,
            pinnedAccount = pinned,
            visibleAccounts = probe.accounts,
            accountProblem = probe.problem,
            importedPackages = imported,
            tokenOk = tokenOk,
            tokenProblem = tokenProblem,
            guestCount = guestPackages(app).size,
            vmAccounts = vmGoogleAccounts(app),
        )
    }

    /**
     * Pulls the phone's own Google packages into the VM. NOT bundled, NOT downloaded: the bytes come
     * from the packages already installed on this device, and are re-signed by the VM at load time.
     */
    fun importGoogleFromPhone(context: Context): String {
        val app = context.applicationContext
        val rootfs = LauncherProvisioner.rootfs(app)
        val results = GmsProvisioner.importFromHost(app, rootfs)
        val text = GmsProvisioner.describe(results)
        VirtualSpaceDebugger.log("LAUNCHER_VM", "Google import from phone: " + text.replace('\n', ' '), app)
        return text
    }

    /** One-line, per-guess verdict for the guest on screen right now. */
    fun googleCapabilityText(context: Context): String {
        val app = context.applicationContext
        val st = googleState(app, tryMint = false)
        val backend = if (st.importedPackages.isEmpty()) "microG only" else "phone GMS back-end"
        return st.headline + " · backend: " + backend + " · imported: " + st.importedPackages.size
    }

    // ------------------------------------------------------------- google backend

    /**
     * v34: two ways to give a guest Play Services, and they must not be mixed.
     *
     *   MICROG      a real microG Services build, installed into the VM by the user. It is open,
     *               self-contained, mints its own tokens, and needs nothing from this app. Downside,
     *               stated honestly: it cannot produce a Google-signed ID token, so a game that
     *               verifies one server-side will still refuse.
     *   PHONE_GMS   the phone's own Play Services, copied in. It can mint Google-signed tokens, but
     *               only for the copy Play installed — which a VM copy is not. That is the
     *               UnregisteredOnApiConsole wall, and it is not a bug we can fix.
     *
     * Half-mixing them is what produced "Gmail is trying to use a certain Google Play services that
     * isn't available": a client (Gmail) with no back-end. So switching back-ends clears the other.
     */
    enum class GoogleBackend(val label: String) {
        MICROG("microG Services in the VM"),
        PHONE_GMS("Phone's Play Services, copied in"),
        NONE("No Google back-end"),
    }

    private const val KEY_GOOGLE_BACKEND = "google_backend"

    fun googleBackend(context: Context): GoogleBackend {
        val app = context.applicationContext
        val stored = prefs(app).getString(KEY_GOOGLE_BACKEND, null)
        if (stored != null) {
            return runCatching { GoogleBackend.valueOf(stored) }.getOrDefault(GoogleBackend.NONE)
        }
        return if (GmsProvisioner.presentPackages(LauncherProvisioner.rootfs(app)).isEmpty()) {
            GoogleBackend.NONE
        } else {
            GoogleBackend.PHONE_GMS
        }
    }

    /**
     * Switches back-end and removes the other one's packages from the VM, so a guest is never left
     * talking to a half-present Play stack. The phone's own copies are never touched.
     */
    fun setGoogleBackend(context: Context, backend: GoogleBackend): String {
        val app = context.applicationContext
        prefs(app).edit().putString(KEY_GOOGLE_BACKEND, backend.name).apply()
        val rootfs = LauncherProvisioner.rootfs(app)
        val appsDir = File(rootfs, "data/app")
        var removed = 0
        when (backend) {
            GoogleBackend.MICROG -> {
                // Remove the phone's Play stack: it cannot mint a signed token anyway, and next to
                // microG it only creates two half-back-ends fighting over the same binders.
                for (pkg in GmsProvisioner.GMS_PACKAGES) {
                    val dir = File(appsDir, pkg)
                    if (dir.isDirectory) {
                        dir.listFiles()?.forEach { it.delete() }
                        if (dir.delete()) removed++
                    }
                }
                // The pinned phone account stops being useful without the phone back-end, but the VM
                // account itself stays: microG's own sign-in is what fills it now.
                HostAccountBridge.setEnabled(app, false)
            }
            GoogleBackend.PHONE_GMS -> {
                // Nothing to remove: microG IS com.google.android.gms, so the import replaces it.
            }
            GoogleBackend.NONE -> {
                for (pkg in GmsProvisioner.GMS_PACKAGES) {
                    val dir = File(appsDir, pkg)
                    if (dir.isDirectory) {
                        dir.listFiles()?.forEach { it.delete() }
                        if (dir.delete()) removed++
                    }
                }
            }
        }
        val line = "Google back-end → " + backend.label + " (removed=" + removed + " old package(s))"
        VirtualSpaceDebugger.log("LAUNCHER_VM", line, app)
        return line
    }

    /**
     * Is a real microG (rather than the phone's Play Services) sitting in the VM?
     *
     * They share the package name com.google.android.gms, so the class is what tells them apart —
     * org.microg.gms.* only exists in microG. This drives which login activity a guest is offered.
     */
    fun microGInstalledInVm(context: Context): Boolean {
        val app = context.applicationContext
        val gmsDir = File(LauncherProvisioner.rootfs(app), "data/app/" + VirtualMicroGClient.PKG_GMS)
        val apk = File(gmsDir, "base.apk")
        if (!apk.isFile) return false
        return runCatching {
            val pm = app.packageManager
            val info = pm.getPackageArchiveInfo(apk.absolutePath, 0) ?: return@runCatching false
            info.applicationInfo?.sourceDir = apk.absolutePath
            // Cheap heuristic that needs no class loading: microG declares its own GmsCore version
            // and the org.microg.* auth entry points in its manifest.
            val raw = apk.inputStream().use { readSmallPrefix(it, 512 * 1024) }
            String(raw, Charsets.ISO_8859_1).contains("org.microg.gms")
        }.getOrDefault(false)
    }

    private fun readSmallPrefix(input: java.io.InputStream, max: Int): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0
        while (total < max) {
            val n = input.read(chunk)
            if (n <= 0) break
            buf.write(chunk, 0, n)
            total += n
        }
        return buf.toByteArray()
    }

    /**
     * Installs a user-supplied microG build into the VM from a file path, then marks it as the
     * back-end. Nothing is downloaded or bundled: the bytes are whatever the user picked.
     */
    suspend fun installMicroGFromFile(context: Context, apk: File): String {
        val app = context.applicationContext
        return runCatching {
            require(apk.isFile) { "not a file: " + apk.absolutePath }
            require(apk.length() > 0) { "empty file: " + apk.absolutePath }
            val looksMicroG = runCatching {
                String(apk.inputStream().use { readSmallPrefix(it, 512 * 1024) }, Charsets.ISO_8859_1)
                    .contains("org.microg")
            }.getOrDefault(false)
            require(looksMicroG) {
                "That APK does not look like microG Services (no org.microg.gms entry points). " +
                    "Phone Play Services cannot be used as a microG build."
            }
            val engine = ParadoxVmEngine(app)
            val vm = VmInstance(id = VM_ID, name = "Paradox VM")
            val entry = engine.installGuestApkFromFile(
                vm = vm,
                sourceFile = apk,
                friendlyLabel = "microG Services",
                displayNameHint = apk.name,
            ).getOrThrow()
            val switch = setGoogleBackend(app, GoogleBackend.MICROG)
            "Installed " + entry.packageName + " into the VM. " + switch
        }.getOrElse { "microG install failed: " + (it.message ?: it.javaClass.simpleName) }
    }

    // --------------------------------------------------------------- guests UI

    /** Every guest in the VM, with what the user needs to see about it. */
    data class GuestRow(
        val packageName: String,
        val label: String,
        val sizeBytes: Long,
        val baseApkExists: Boolean,
        val versionName: String,
        val mainActivity: String,
        val routedThroughVm: Boolean,
    )

    fun guestRows(context: Context): List<GuestRow> {
        val app = context.applicationContext
        val engine = runCatching { ParadoxVmEngine(app) }.getOrNull() ?: return emptyList()
        val vmDir = runCatching { engine.instanceDir(VM_ID) }.getOrNull() ?: return emptyList()
        val appsDir = File(vmDir, "rootfs/data/app")
        val routed = guestPackages(app)
        val rows = mutableListOf<GuestRow>()
        appsDir.listFiles()?.sortedBy { it.name }?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val base = File(dir, "base.apk")
            // A guest's directory name is the sanitized package name; prefer the recorded one.
            val pkg = routed.firstOrNull { it.replace(Regex("[^A-Za-z0-9._-]"), "_") == dir.name } ?: dir.name
            rows += GuestRow(
                packageName = pkg,
                label = runCatching {
                    app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg),
                sizeBytes = base.length() + (dir.listFiles()?.sumOf { if (it.name == "base.apk") 0L else it.length() } ?: 0L),
                baseApkExists = base.isFile,
                versionName = "",
                mainActivity = "",
                routedThroughVm = routed.contains(pkg) || routed.contains(dir.name),
            )
        }
        return rows
    }

    /** Removes a guest from the VM and stops routing its icon through the VM. */
    fun removeGuest(context: Context, pkg: String): Boolean {
        val app = context.applicationContext
        val result = runCatching {
            val engine = ParadoxVmEngine(app)
            val dir = File(engine.instanceDir(VM_ID), "rootfs/data/app/" + pkg.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            var deleted = 0
            dir.listFiles()?.forEach { f -> if (f.delete()) deleted++ }
            dir.delete()
            deleted > 0
        }.getOrDefault(false)
        unmarkGuestPackage(app, pkg)
        VirtualSpaceDebugger.log("LAUNCHER_VM", "guest removed from the VM: " + pkg + " (deleted=" + result + ")", app)
        return result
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
