/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * paradox-vm-2: provisioning the VM's Google back-end from the HOST DEVICE.
 *
 * Design constraint that shapes everything here: **Paradox VM never bundles, mirrors or downloads
 * Google's APKs.** The APKs already installed on the user's own phone are theirs; the VM reads them
 * from `/data/app/...` (or via `PackageManager`) and keeps the copies inside its private files dir,
 * exactly the way it already copies any other guest APK.
 *
 * The three-hundred-pound gorilla: `ApplicationInfo.sourceDir` for a stably-installed system app is
 * world-readable, so copying works. For a **rolled-forward GMS** installed through Play, the base
 * APK can live in an update dir whose SELinux label blocks us. [planImport] therefore reports the
 * reason a package cannot be imported instead of failing silently — "GMS is present but unreadable"
 * is a completely different problem from "GMS is not installed", and the user needs to know which.
 */
object GmsProvisioner {

    /**
     * Packages that make up the Play stack a VM guest may need.
     *
     * v2.2: the first pass only listed six names and the device report came back "3 imported,
     * 3 absent" — on a phone that has the whole Google stack. The missing pieces were the real
     * ones: `com.google.android.gm` (Gmail) and the Play Games / GSF front-ends. A guest that binds
     * to a service in a package we never imported gets no answer at all, which is exactly the
     * "clicked Google and nothing happened" symptom.
     */
    val GMS_PACKAGES: List<String> = listOf(
        // --- core Play Services / store / framework ---
        VirtualMicroGClient.PKG_GMS,        // com.google.android.gms
        VirtualMicroGClient.PKG_VENDING,    // com.android.vending
        VirtualMicroGClient.PKG_GSF,        // com.google.android.gsf
        "com.google.android.gsf.login",
        // --- first-party apps that other apps bind to / expect to exist ---
        "com.google.android.gm",            // Gmail — its AccountSetup runs during Google sign-in
        "com.google.android.play.games",    // Play Games app
        "com.google.android.apps.docs",     // Drive (used by Gmail attachments)
        // v2.12: the real editors. The ~2 MB "docs" package is only the Drive integration stub;
        // documents open from com.google.android.apps.docs.editors.docs / .sheets.
        "com.google.android.apps.docs.editors.docs",
        "com.google.android.apps.docs.editors.sheets",
        "com.google.android.gms.location.history",
        "com.google.android.googlequicksearchbox",
    )

    enum class ImportOutcome { COPIED, ALREADY_PRESENT, NOT_INSTALLED, NOT_READABLE, FAILED }

    /**
     * Pure JVM-testable decision for one package: what should the provisioner do?
     *
     * @param installed       the host has this package name
     * @param sourceDir       its base APK path on the host, or null
     * @param apkReadable     the VM process can actually open that file
     * @param alreadyInVm     `<vm>/rootfs/data/app/<pkg>/base.apk` already exists
     */
    /**
     * v33: components that are USELESS without Play Services.
     *
     * The reference device ended up with Gmail imported alone, which produced
     * "Gmail is trying to use a certain Google Play services that isn't available" — a real, correct
     * error: Gmail is a client, it needs com.google.android.gms next to it. An app that depends on the
     * Play stack must never be imported without it, so `importFromHost` pulls the core in automatically.
     */
    val GMS_DEPENDENT: Set<String> = setOf(
        "com.google.android.gm",                       // Gmail
        "com.google.android.apps.docs",                // Drive
        "com.google.android.apps.docs.editors.docs",   // Docs
        "com.google.android.apps.docs.editors.sheets", // Sheets
        "com.google.android.play.games",               // Play Games
        "com.google.android.googlequicksearchbox",     // Google app
        "com.google.android.gms.location.history",
    )

    /** The minimum needed for any of the above to work at all. */
    val CORE_STACK: List<String> = listOf(
        VirtualMicroGClient.PKG_GMS,     // com.google.android.gms
        VirtualMicroGClient.PKG_GSF,     // com.google.android.gsf
    )

    /**
     * Pure, testable: which packages must actually be imported for [requested] to function.
     * Core stack first so a partial import still leaves a working back-end.
     */
    internal fun resolveImportSet(requested: List<String>, presentInVm: Set<String>): List<String> {
        val needsCore = requested.any { GMS_DEPENDENT.contains(it) }
        val core = if (needsCore) CORE_STACK.filterNot { presentInVm.contains(it) } else emptyList()
        return (core + requested.filterNot { core.contains(it) }).distinct()
    }

    internal fun planImport(
        installed: Boolean,
        sourceDir: String?,
        apkReadable: Boolean,
        alreadyInVm: Boolean,
    ): ImportOutcome = when {
        alreadyInVm -> ImportOutcome.ALREADY_PRESENT
        !installed || sourceDir.isNullOrBlank() -> ImportOutcome.NOT_INSTALLED
        // Present but SELinux/Play-update-protected: actionable, and NOT the same as missing.
        !apkReadable -> ImportOutcome.NOT_READABLE
        else -> ImportOutcome.COPIED
    }

    /**
     * Pure JVM-testable: should the Import action be enabled with a different label?
     * Keeps the UI honest about which of the two very different situations it is in.
     */
    internal fun importButtonLabel(anyInstalled: Boolean, anyReadable: Boolean, anyAlreadyInVm: Boolean): String = when {
        anyAlreadyInVm && !anyReadable -> "Google apps already in VM"
        !anyInstalled -> "Google apps not found on this phone"
        !anyReadable -> "Google apps protected — reinstall from Play, then retry"
        else -> "Import Google apps from this phone"
    }


    /**
     * paradox-vm-2: the "arbitrary provider APK" path.
     *
     * Point this at any APK on disk — an exported GMS, microG, a Play Services derivative — and it
     * lands in the VM's own `data/app/<pkg>/` so the existing loader picks it up. Nothing is
     * downloaded or resolved remotely; the bytes come from a file the user chose.
     *
     * Returns the imported package name on success, or an error string.
     */
    fun installProviderApk(context: Context, vmRootfs: File, apk: File): Result<String> = runCatching {
        require(apk.isFile && apk.length() > 0) { "not a readable APK: ${apk.absolutePath}" }
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: error("not a parseable APK: ${apk.name}")
        val pkg = info.packageName?.trim().orEmpty()
        require(pkg.isNotBlank()) { "APK declares no package name" }
        require(pkg.contains('.') && !pkg.startsWith("android.")) { "refusing to host '$pkg' as a provider" }
        val dstDir = File(vmRootfs, "data/app/$pkg").apply { mkdirs() }
        val dstApk = File(dstDir, "base.apk")
        apk.inputStream().use { inp -> dstApk.outputStream().use { outp -> inp.copyTo(outp, 1 shl 16) } }
        dstApk.setReadable(true, false)
        dstApk.setWritable(false, false)
        pkg
    }

    data class ItemResult(
        val pkg: String,
        val outcome: ImportOutcome,
        val detail: String,
        val bytes: Long = 0L,
    )

    /** v2.5: the report never comes back completely silent again. */
    fun describeImport(results: List<ItemResult>): String {
        if (results.isEmpty()) return emptyImportExplanation(0)
        val lines = results.map { describeOne(it) }.toMutableList()
        val copied = results.count { it.outcome == ImportOutcome.COPIED }
        val present = results.count { it.outcome == ImportOutcome.ALREADY_PRESENT }
        val protectedCount = results.count { it.outcome == ImportOutcome.NOT_READABLE }
        val absent = results.count { it.outcome == ImportOutcome.NOT_INSTALLED }
        lines += ""
        lines += "imported=$copied present=$present protected=$protectedCount absent=$absent"
        if (copied == 0 && present == 0) {
            lines += ""
            lines += emptyImportExplanation(0)
        }
        return lines.joinToString("\n")
    }

    /**
     * Copies every GMS-family package from the host into `<vmRootfs>/data/app/<pkg>/`.
     * Never throws; returns one [ItemResult] per package so the caller can show a real report.
     */
    fun importFromHost(
        context: Context,
        vmRootfs: File,
        extraPackages: List<String> = emptyList(),
        /** v2.2: called before each package so the screen can show progress instead of freezing. */
        onProgress: ((index: Int, total: Int, pkg: String) -> Unit)? = null,
        /** v2.2: polled between packages so a long import can be cancelled. */
        isCancelled: () -> Boolean = { false },
    ): List<ItemResult> {
        val pm = context.packageManager
        val out = ArrayList<ItemResult>()
        val requested = (GMS_PACKAGES + extraPackages).distinct()
        // v33: never import a Play-stack client on its own — see GMS_DEPENDENT.
        val already = presentPackages(vmRootfs).toSet()
        val targets = resolveImportSet(requested, already)
        for ((i, pkg) in targets.withIndex()) {
            if (isCancelled()) break
            onProgress?.invoke(i + 1, targets.size, pkg)
            out += runCatching { importOne(context, pm, vmRootfs, pkg) }
                .getOrElse { err ->
                    ItemResult(pkg, ImportOutcome.FAILED, "${err.javaClass.simpleName}: ${err.message}")
                }
        }
        return out
    }

    /**
     * v2.2: every package we know about, plus the ones this device actually has, so the report can
     * say "not installed here" once instead of the user wondering whether the import is broken.
     */
    fun installedPackagesOnDevice(context: Context, candidates: List<String> = GMS_PACKAGES): List<String> {
        val pm = context.packageManager
        return candidates.filter { pkg -> runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess }
    }

    private fun importOne(context: Context, pm: PackageManager, vmRootfs: File, pkg: String): ItemResult {
        val dstDir = File(vmRootfs, "data/app/$pkg")
        val dstApk = File(dstDir, "base.apk")
        val already = dstApk.isFile && dstApk.length() > 0

        val info: ApplicationInfo? = resolveApplicationInfo(pm, pkg)

        val sourceDir = info?.sourceDir
        val readable = sourceDir?.let { File(it).canRead() } ?: false

        return when (val plan = planImport(info != null, sourceDir, readable, already)) {
            ImportOutcome.ALREADY_PRESENT -> ItemResult(pkg, plan, "already imported", dstApk.length())
            ImportOutcome.NOT_INSTALLED -> ItemResult(pkg, plan, "not installed on this device")
            ImportOutcome.NOT_READABLE -> {
                // v2.10: make the protected case COMPLETABLE instead of a dead end.
                // The Play-updated GMS lives in a directory SELinux will not let us read, and on
                // vivo/Funtouch that is the normal state — not an edge case. So we stage the exact
                // destination the loader expects, tell the user the precise file to save there, then
                // re-check on the next import instead of asking them to understand /data/app.
                dstDir.mkdirs()
                ItemResult(
                    pkg, plan,
                    "PROTECTED — Play's update directory cannot be read by any app. Save this " +
                        "package's APK as: ${dstApk.absolutePath}  (then re-open this screen; it " +
                        "will be detected automatically). Source reported by the system: $sourceDir",
                )
            }
            ImportOutcome.COPIED, ImportOutcome.FAILED -> {
                dstDir.mkdirs()
                val src = File(sourceDir!!)
                // v2.2: a package already imported at the same size is not copied again — GMS alone
                // is ~188 MB and a second pass over the whole stack felt like a freeze on device.
                if (dstApk.isFile && dstApk.length() == src.length()) {
                    return ItemResult(pkg, ImportOutcome.ALREADY_PRESENT, "already imported (same size)", dstApk.length())
                }
                runCatching {
                    src.inputStream().use { inp -> dstApk.outputStream().use { outp -> inp.copyTo(outp, 1 shl 16) } }
                    dstApk.setReadable(true, false)
                    dstApk.setWritable(false, false)
                    // Splits live next to the base APK; copy those too, they carry dex + libs.
                    copySplits(info, dstDir)
                }.fold(
                    onSuccess = { ItemResult(pkg, ImportOutcome.COPIED, "imported from ${src.parentFile?.name}", dstApk.length()) },
                    onFailure = { err ->
                        runCatching { dstApk.delete() }
                        ItemResult(pkg, ImportOutcome.FAILED, "${err.javaClass.simpleName}: ${err.message}")
                    },
                )
            }
        }
    }

    /** A split APK lives in the same directory as the base APK: `split_config.arm64_v8a.apk` etc. */
    private fun copySplits(info: ApplicationInfo?, dstDir: File) {
        val splitDirs = info?.splitSourceDirs ?: return
        for (split in splitDirs) {
            val f = File(split)
            if (!f.isFile || !f.canRead()) continue
            runCatching {
                val dst = File(dstDir, f.name)
                f.inputStream().use { inp -> dst.outputStream().use { outp -> inp.copyTo(outp, 1 shl 16) } }
                dst.setReadable(true, false)
                dst.setWritable(false, false)
            }
        }
    }


    /**
     * v2.5: find a package's ApplicationInfo by every route Android offers.
     *
     * On Android 11+ a package the caller cannot see makes `getApplicationInfo` throw
     * NameNotFoundException — indistinguishable from "not installed" unless you look at the other
     * routes. That is exactly what turned a working 3-package import into an empty report on
     * 2026-12-03 05:13. `getInstalledApplications` and the archived/disabled flag combinations can
     * still see such a package, so we try all of them before reporting NOT_INSTALLED.
     */
    private fun resolveApplicationInfo(pm: PackageManager, pkg: String): ApplicationInfo? {
        val direct = runCatching {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }.getOrNull()
        if (direct != null) return direct
        val flags = listOf(
            PackageManager.MATCH_DISABLED_COMPONENTS,
            PackageManager.MATCH_UNINSTALLED_PACKAGES,
            PackageManager.MATCH_ALL,
            PackageManager.GET_META_DATA,
        )
        for (f in flags) {
            val viaFlag = runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, f)
            }.getOrNull()
            if (viaFlag != null) return viaFlag
        }
        return runCatching {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(PackageManager.GET_META_DATA).firstOrNull { it.packageName == pkg }
        }.getOrNull()
    }

    /**
     * v2.5: why did the import see nothing? Pure and JVM-testable.
     *
     * Android 11+ hides packages we did not declare in `<queries>`. Reporting "nothing imported"
     * without saying that leaves the user thinking the feature is broken.
     */
    internal fun emptyImportExplanation(visibleGooglePackages: Int): String = if (visibleGooglePackages == 0) {
        "None of the Google packages are visible to this app. Android 11+ hides other apps unless " +
            "they are declared in the manifest's <queries> — this build declares them, so if you " +
            "still see zero, the phone's package manager is filtering them (some ROMs do this for " +
            "GMS). Publish the app targetSdk below 30 or use the exported-APK route instead."
    } else {
        "Visible Google packages: $visibleGooglePackages, but none could be copied."
    }

    /** Human-readable one-liner per package for the provisioning report. */
    fun describeOne(r: ItemResult): String = describe(listOf(r))

    fun describe(results: List<ItemResult>): String = results.joinToString("\n") { r ->
        val kb = if (r.bytes > 0) " (${r.bytes / 1024} KB)" else ""
        "${r.pkg}: ${r.outcome.name.lowercase()}$kb — ${r.detail}"
    }

    /**
     * v2.4: what the VM currently has, for the header status chip.
     *
     * The launcher shows "Setup Needed" whenever no back-end package is present. After a partial
     * import that is accurate, but it should name what is missing instead of leaving the user to
     * open a screen and read counts.
     */
    fun presentPackages(vmRootfs: File): List<String> =
        runCatching {
            GMS_PACKAGES.filter { pkg -> hasUsableApk(File(vmRootfs, "data/app/$pkg")) }
        }.getOrDefault(emptyList())

    /**
     * v2.10: an APK the USER saved counts, whatever it is called.
     *
     * A file manager will happily write `GmsCore.apk` or `base(1).apk`; insisting on exactly
     * `base.apk` meant a correct manual import still reported "no Google back-end in this VM".
     */
    fun hasUsableApk(pkgDir: File): Boolean {
        if (!pkgDir.isDirectory) return false
        val files = pkgDir.listFiles() ?: return false
        return files.any { f ->
            f.isFile && f.length() > 64 * 1024 &&
                (f.name.endsWith(".apk", ignoreCase = true) || f.name == "base.apk")
        }
    }

    /** v2.10: does the VM have a Google back-end AND the Play Services that Gmail actually wants? */
    fun backendVerdict(vmRootfs: File): String {
        val present = presentPackages(vmRootfs)
        if (present.isEmpty()) return "no Google back-end in this VM"
        val hasGms = present.contains("com.google.android.gms")
        val hasVending = present.contains("com.android.vending")
        val hasGsf = present.contains("com.google.android.gsf")
        val missing = buildList {
            if (!hasGms) add("Play Services (gms)")
            if (!hasGsf) add("GSF")
            if (!hasVending) add("Play Store (vending)")
        }
        if (missing.isEmpty()) return "Google back-end complete (${present.size} packages)"
        return "partial back-end — missing " + missing.joinToString(", ") +
            ". Gmail shows \"Play services not available\" until the missing pieces are present."
    }

    /** v2.4: "3/9 present — missing gm, play.games, …" for the status line. */
    fun availabilitySummary(vmRootfs: File): String {
        val present = presentPackages(vmRootfs)
        val missing = GMS_PACKAGES - present.toSet()
        if (present.isEmpty()) return "no Google back-end in this VM"
        if (missing.isEmpty()) return "all ${GMS_PACKAGES.size} Google packages present"
        val short = missing.joinToString(", ") { it.removePrefix("com.google.android.").removePrefix("com.android.") }
        return "${present.size}/${GMS_PACKAGES.size} Google packages present — missing: $short"
    }
}
