/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import java.io.File

/**
 * m46: ordering + diagnostics for preloading a guest's critical native libraries.
 *
 * Extracted from [VirtualSpaceRuntime.preloadGuestNativeLibs] so the sequencing that decides
 * whether `System.loadLibrary()` can ever work inside a guest is JVM-testable.
 *
 * Why the order matters (MT Manager, `bin.mt.plus.canary`, 2026-12-03 00:56:37):
 *
 * ```
 * NATIVE_PRELOAD  m43: critical preload for bin.mt.plus.canary loaded=0 failed=8 resolved=8
 * APP             Application init failed for bin.mt.plus.canary: InvocationTargetException
 * ULE             No implementation found for void l.֫ۢ.<clinit>()
 * ```
 *
 * Every `.so` was found (resolved=8) and every single one failed to load, and nothing said why.
 * The cause is structural: MT Manager's `AppComponentFactory` (`l.ܽ᩶`) runs
 * `System.loadLibrary("mt1")` from the static initialiser of the class that implements
 * `instantiateApplication`. That is BEFORE `LoadedApk.makeApplication` — i.e. before the point
 * where the VM preloaded natives. `System.loadLibrary` resolves through
 * `LoadedApk.mClassLoader` → `findLibrary()`, which drops the request on the floor when the path
 * list was never expanded, hence `No implementation found`.
 *
 * So: dependency-free libs must be loaded FIRST (they make the ACF's own `loadLibrary` succeed),
 * and the packer's protector/guard libs must be loaded LAST (they hook `art::JavaVMExt`,
 * `RegisterNatives`, and often `kill(getpid(), SIGKILL)` when they dislike the process shape —
 * loading them early poisons the loads that follow and leaves no trace of why).
 */
internal object GuestNativePreloadPolicy {

    /**
     * Loading order: independent bases first (the ones an ACF's `System.loadLibrary` will ask
     * for), protectors/guards last. Names are matched case-insensitively on the file name.
     */
    val LOAD_PHASES: List<List<String>> = listOf(
        // Phase 0 — plain tool libraries an AppComponentFactory loads by bare name, ordered so
        // that intra-phase alphabetical sorting cannot put the hooking runtime first.
        listOf("libmt1.so", "libmt2.so", "libmt3.so", "libffmpeg.so", "libffmpegjni.so", "libhook.so"),
        // Phase 1 — hooking runtime that depends on libhook being mapped already.
        listOf("liblsplant.so"),
        // Phase 2 — packers' own protectors: they install anti-debug/anti-hook and may self-kill.
        listOf("libmtprotect.so", "libmtguard.so", "libdexprotector.so", "libjiagu.so"),
    )

    /**
     * Libraries that assert on the process shape and take the whole guest down when they lose
     * (kill(getpid(), SIGKILL)/abort → Android reports SIGNALED/SIGKILL with no tombstone).
     * Preloading them buys nothing because the guest re-loads them itself; deferring them keeps
     * the failures of the *other* libraries observable.
     */
    val DEFER_SELF_KILLING_LIBS = setOf(
        "libmtprotect.so",
        "libmtguard.so",
        "libpairipcore.so",
        "libanogs.so",
        "libtersafe.so",
        "libdexprotector.so",
        "libjiagu.so",
    )

    /**
     * Pure JVM-testable: the phase index a library belongs to (10 = "after all phases").
     */
    fun phaseOf(name: String): Int {
        val lower = name.lowercase()
        LOAD_PHASES.forEachIndexed { index, phase ->
            if (phase.any { it.equals(lower, ignoreCase = true) }) return index
        }
        return LOAD_PHASES.size
    }

    /**
     * Pure JVM-testable: stable ordering — phase first, then the position inside that phase, then
     * name, so two runs against the same APK always load in the same order.
     */
    fun orderForLoad(names: Collection<String>): List<String> = names.sortedWith(
        compareBy(
            { phaseOf(it) },
            { name ->
                val lower = name.lowercase()
                LOAD_PHASES.getOrNull(phaseOf(name))
                    ?.indexOfFirst { it.equals(lower, ignoreCase = true) }
                    ?.takeIf { it >= 0 } ?: Int.MAX_VALUE
            },
            { it.lowercase() },
        ),
    )

    fun shouldDefer(name: String): Boolean = name.lowercase() in DEFER_SELF_KILLING_LIBS

    /**
     * Why `System.loadLibrary` inside the guest cannot resolve a library that IS present on disk,
     * expressed as the one fact the user needs: the VM preloads natives AFTER the factory that
     * needs them has already run.
     */
    fun describeAcfEncryptedNativeGap(guestPkg: String, acfClass: String, failedLibs: List<String>): String =
        "NATIVE INIT FAILED for $guestPkg: its AppComponentFactory ($acfClass) calls " +
            "System.loadLibrary() from the static initialiser that implements instantiateApplication, " +
            "i.e. BEFORE the VM can preload ${if (failedLibs.isEmpty()) "its libraries" else failedLibs.joinToString(", ")}. " +
            "loadLibrary resolves through LoadedApk.mClassLoader.findLibrary(), so every JNI method in " +
            "that class aborts with 'No implementation found'. This is an ACF-encrypted/packed app " +
            "(MT Manager class of packer), not a missing ABI split."

    /**
     * One-line reason a single `Runtime.load0` attempt failed, including the dynamic-linker
     * message that the old code discarded.
     */
    fun describeLoadFailure(name: String, source: String, error: Throwable?): String {
        val root = error?.let { VirtualSpaceDebugger.rootCause(it) }
        val detail = when {
            root == null -> "unknown failure (load0 returned without throwing)"
            root is UnsatisfiedLinkError -> root.message.orEmpty()
            else -> "${root.javaClass.simpleName}: ${root.message.orEmpty()}"
        }
        val hint = when {
            detail.contains("is 32-bit instead of 64-bit", ignoreCase = true) ->
                " [ABI mismatch: this APK ships only 32-bit natives; launch it through the ARM32 engine]"
            detail.contains("has text relocations", ignoreCase = true) ->
                " [obsolete text relocations — the library cannot be mapped on API 23+]"
            detail.contains("cannot locate symbol", ignoreCase = true) ->
                " [unresolved symbol: a dependency library was not loaded first]"
            detail.contains("library", ignoreCase = true) && detail.contains("not found", ignoreCase = true) ->
                " [a DT_NEEDED dependency is missing from the search path]"
            else -> ""
        }
        return "$name from $source: $detail$hint"
    }

    /**
     * Pure JVM-testable: should the host JVM emulate the guest class loader for the packer case?
     * True only when the factory explicitly publishes a class loader (MT Manager's does), because
     * that is the one path where the VM can still be in control of `findLibrary`.
     */
    fun shouldAdoptFactoryClassLoader(factoryReturned: ClassLoader?, defaultLoader: ClassLoader): Boolean {
        if (factoryReturned == null) return false
        if (factoryReturned === defaultLoader) return false
        return factoryReturned is dalvik.system.BaseDexClassLoader
    }

    /** Convenience: does [dir] look like a runnable native directory for [name]? */
    fun isUsableLibrary(file: File?): Boolean =
        file != null && file.isFile && file.canRead() && file.length() > 0L
}
