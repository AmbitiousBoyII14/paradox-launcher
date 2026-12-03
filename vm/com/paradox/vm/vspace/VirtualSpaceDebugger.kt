/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date

/**
 * Real-Time Runtime Debugger & Real-Time Crash Catcher for Paradox Virtual Space.
 *
 * Continuously writes timestamped, multi-process-safe entries to two persistent .txt files:
 *  1. <filesDir>/logs/paradox_runtime_debug.txt  (live runtime events, hooks, classloads, activity lifecycle)
 *  2. <filesDir>/logs/paradox_crash_catcher.txt  (all uncaught/caught guest crashes, root causes, stacktraces, native logcat tail)
 *
 * Supports 1-tap export to phone Downloads/ParadoxVM/ (.txt files) via MediaStore (no storage permission needed on Android 10-15)
 * and sharing via FileProvider.
 */
object VirtualSpaceDebugger {
    enum class LogKind { CRASH, RUNTIME }

    const val RUNTIME_FILE_NAME = "paradox_runtime_debug.txt"
    const val CRASH_FILE_NAME = "paradox_crash_catcher.txt"

    private const val TAG = "ParadoxDebug"
    private const val MAX_FILE_BYTES = 512 * 1024L // 512 KB rolling cap

    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()
    private val harvestLock = Any()

    @Volatile private var appFilesDir: File? = null
    @Volatile private var processTag: String = "main"

    /** m45: the trimmed process tag this process writes into every log line (`main`, `vp0`, `vgms`…). */
    fun currentProcessTag(): String = processTag

    fun init(context: Context, procName: String) {
        appFilesDir = context.filesDir
        processTag = procName.substringAfterLast(':', "main").ifBlank { "main" }
        logsDir(context)
    }

    fun initForDir(baseDir: File, procTag: String = "test") {
        appFilesDir = baseDir
        processTag = procTag
        File(baseDir, "logs").mkdirs()
    }

    /**
     * Where logs are written. Since v2.15 that is a folder the user can actually reach with a file
     * manager: /storage/emulated/0/Launcher. Guest processes (slots, :vgms, children) are not allowed to
     * write there under scoped storage, so they keep using the app's private dir — but every parent
     * process mirrors the same lines to the public folder, and the Debugger screen can export the lot.
     */
    fun logsDir(context: Context? = null): File {
        val ctx = context?.applicationContext
        if (ctx != null) {
            val external = externalLogsDir(ctx)
            if (external != null) return external
        }
        val base = context?.filesDir ?: appFilesDir ?: File("/data/local/tmp")
        return File(base, "logs").apply { mkdirs() }
    }

    /**
     * Public, user-visible log folder: /storage/emulated/0/Launcher
     *
     * Only returned when a write actually succeeds. `canWrite()` lies under scoped storage — it reports
     * true and then the write throws — so we probe with a real file and fall back to the private dir.
     */
    fun externalLogsDir(context: Context): File? = runCatching {
        val dir = File(Environment.getExternalStorageDirectory(), "Launcher")
        if (!dir.exists()) dir.mkdirs()
        if (!dir.isDirectory) return@runCatching null
        val probe = File(dir, ".paradox_write_probe")
        val ok = runCatching {
            probe.writeText("ok")
            probe.delete()
            true
        }.getOrDefault(false)
        if (ok) dir else null
    }.getOrNull()

    /** True when the public folder is genuinely writable right now. */
    fun canWriteExternal(context: Context): Boolean = externalLogsDir(context) != null

    /** The app-private copies, which guests also write to. */
    fun privateLogsDir(context: Context): File =
        File(context.applicationContext.filesDir, "logs").apply { mkdirs() }

    /**
     * Copies every log the VM has (public + private, including guest-process lines) into one file the
     * user can pick up later, and returns it. Used by the Debugger screen's Export action.
     */
    fun exportBundle(context: Context): File? = runCatching {
        val ctx = context.applicationContext
        val outDir = externalLogsDir(ctx) ?: return@runCatching null
        val stamp = synchronized(timeFmt) { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) }
        val out = File(outDir, "paradox_logs_" + stamp + ".txt")
        out.bufferedWriter().use { w ->
            w.write("# Paradox VM log bundle " + stamp + "\n")
            w.write("# host package: " + ctx.packageName + "\n\n")
            for (dir in listOfNotNull(externalLogsDir(ctx), privateLogsDir(ctx))) {
                dir.listFiles()?.filter { it.isFile && it.extension == "txt" }?.forEach { f ->
                    if (f.absolutePath == out.absolutePath) return@forEach
                    w.write("===== " + f.absolutePath + " (" + f.length() + " B) =====\n")
                    runCatching { w.write(f.readText()) }
                    w.write("\n")
                }
            }
        }
        out
    }.getOrNull()

    fun runtimeLogFile(context: Context? = null): File =
        File(logsDir(context), RUNTIME_FILE_NAME)

    fun crashLogFile(context: Context? = null): File =
        File(logsDir(context), CRASH_FILE_NAME)

    fun log(category: String, message: String, context: Context? = null) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val pid = runCatching { Process.myPid() }.getOrDefault(0)
        val line = "[$ts][$processTag:pid=$pid][$category] $message\n"
        runCatching { Log.i(TAG, "[$category] $message") }
        appendSafe(runtimeLogFile(context), line)
    }

    fun warn(category: String, message: String, context: Context? = null) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val pid = runCatching { Process.myPid() }.getOrDefault(0)
        val line = "[$ts][$processTag:pid=$pid][WARN/$category] $message\n"
        runCatching { Log.w(TAG, "[$category] $message") }
        appendSafe(runtimeLogFile(context), line)
    }

    fun recordCrash(
        context: Context?,
        guestLabel: String,
        guestPkg: String,
        stage: String,
        throwable: Throwable?,
        extraDetail: String = "",
    ): String {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val root = throwable?.let { rootCause(it) }
        val stack = if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sw.toString().take(5000)
        } else {
            extraDetail.ifBlank { "(no Java stacktrace)" }
        }
        val hint = if (root != null) buildFriendlyHint(root, throwable ?: root) else extraDetail.ifBlank { "Guest app stopped unexpectedly." }
        val recentTrace = readRuntimeLogTail(context, maxLines = 25)
        val nativeTail = captureRecentLogcatErrors()

        val entry = buildString {
            val pid = runCatching { Process.myPid() }.getOrDefault(0)
            val api = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
            val rel = runCatching { Build.VERSION.RELEASE }.getOrDefault("?")
            val mfg = runCatching { Build.MANUFACTURER }.getOrDefault("Android")
            val mdl = runCatching { Build.MODEL }.getOrDefault("Device")
            append("================================================================\n")
            append("CRASH TIME : $ts\n")
            append("PROCESS    : $processTag (pid=$pid, Android $rel / api=$api, device=$mfg $mdl)\n")
            append("APP        : $guestLabel ($guestPkg)\n")
            append("STAGE      : $stage\n")
            append("DIAGNOSIS  : $hint\n")
            if (extraDetail.isNotBlank() && throwable != null) {
                append("DETAIL     : $extraDetail\n")
            }
            append("--- JAVA STACKTRACE ---\n")
            append(stack.trimEnd()).append('\n')
            if (throwable != null && hasMangledFrames(stack)) {
                // m45: hand the reader the single piece of information the VM can supply here.
                append("--- NOTE ---\n")
                append("Frames are R8/ProGuard-mangled (r8-map-id-…). Deobfuscate with the app's own\n")
                append("mapping.txt to map them to real class/method names before judging the cause.\n")
            }
            if (recentTrace.isNotBlank()) {
                append("--- RECENT RUNTIME DEBUGGER TRACE ---\n")
                append(recentTrace.trimEnd()).append('\n')
            }
            if (nativeTail.isNotBlank()) {
                append("--- RECENT LOGCAT ERRORS ---\n")
                append(nativeTail.trimEnd()).append('\n')
            }
            append("================================================================\n\n")
        }

        appendSafe(crashLogFile(context), entry)
        log("CRASH", "Captured crash for $guestPkg at $stage: ${root?.javaClass?.simpleName ?: extraDetail}: ${root?.message.orEmpty()}", context)
        return entry
    }

    fun readRuntimeLog(context: Context): String = runCatching {
        val f = runtimeLogFile(context)
        if (f.isFile) f.readText() else ""
    }.getOrDefault("")

    fun readCrashLog(context: Context): String = runCatching {
        if (processTag == "main") runCatching { harvestProcessExits(context) }
        val f = crashLogFile(context)
        if (f.isFile) f.readText() else ""
    }.getOrDefault("")

    fun readRuntimeLogTail(context: Context?, maxLines: Int = 30): String = runCatching {
        val f = runtimeLogFile(context)
        if (!f.isFile) return ""
        f.readLines().takeLast(maxLines).joinToString("\n")
    }.getOrDefault("")

    /**
     * Reads up to [maxChars] from the tail of a log file for lag-free Compose rendering,
     * while Save .txt / Share / Copy always operate on the full file.
     */
    fun readLogPreview(context: Context, kind: LogKind, maxChars: Int = 96_000): String {
        val full = if (kind == LogKind.CRASH) readCrashLog(context) else readRuntimeLog(context)
        return if (full.length <= maxChars) full
        else "... [showing latest ${maxChars / 1024} KB of ${full.length / 1024} KB — Save .txt exports full log] ...\n\n" +
            full.takeLast(maxChars)
    }

    private fun truncateFileZero(file: File) {
        runCatching {
            file.parentFile?.mkdirs()
            java.io.FileOutputStream(file, false).use { fos ->
                fos.channel.truncate(0L)
                fos.flush()
            }
        }.onFailure {
            runCatching { file.delete() }
            runCatching { file.writeText("") }
        }
    }

    // ------------------------------------------------------------------
    // m45: guest native-abort breadcrumbs
    // ------------------------------------------------------------------

    /** How long a recorded breadcrumb stays "recent" when attaching it to a harvested exit. */
    private const val BREADCRUMB_TTL_MS = 90_000L
    private const val MAX_BREADCRUMBS = 80

    /**
     * Called by the guest-side abort hook ([VirtualSpaceHooks]) right before a fatal guest abort.
     *
     * Why this exists: when a Unity/PairIP guest aborts natively, Android's tombstone for a
     * `:vpX` process frequently carries no `--- NATIVE TOMBSTONE / EXIT TRACE ---` at all
     * (observed for Takashi, 2026-12-03 00:08:53, RSS 284MB). The process then dies of
     * SIGKILL and the crash file says nothing about *where* it died. A breadcrumb written from
     * the JVM side survives the process death because it is flushed to disk first, so the
     * harvester can attach it to the tombstone-less exit.
     */
    fun noteGuestNativeAbort(context: Context?, guestPkg: String, detail: String) {
        val f = File(logsDir(context), "native_abort_breadcrumbs.txt")
        val ts = System.currentTimeMillis()
        val line = "$ts\t${processTag}\t${guestPkg.ifBlank { "?" }}\t${detail.replace('\n', ' ').take(400)}\n"
        synchronized(lock) {
            runCatching {
                val existing = if (f.isFile) f.readLines().filter { it.isNotBlank() } else emptyList()
                val trimmed = existing.filter { row ->
                    (row.substringBefore('\t').toLongOrNull() ?: 0L) > ts - 10 * 60_000L
                }
                f.writeText((trimmed + line).takeLast(MAX_BREADCRUMBS).joinToString("\n") + "\n")
            }
        }
        warn("NATIVE_ABORT", "Guest abort breadcrumb ($guestPkg): $detail", context)
    }

    /** Latest breadcrumb recorded for [guestPkg] within [BREADCRUMB_TTL_MS] of [atMs], if any. */
    internal fun readRecentBreadcrumb(context: Context?, guestPkg: String, atMs: Long): String {
        val f = File(logsDir(context), "native_abort_breadcrumbs.txt")
        if (!f.isFile) return ""
        return runCatching {
            for (row in f.readLines().asReversed()) {
                val parts = row.split('\t')
                if (parts.size < 4) continue
                if (parts[2] != guestPkg) continue
                val ts = parts[0].toLongOrNull() ?: continue
                if (atMs > 0L && ts > atMs) continue
                if (atMs > 0L && atMs - ts > BREADCRUMB_TTL_MS) continue
                return@runCatching parts.drop(3).joinToString("\t")
            }
            ""
        }.getOrDefault("")
    }

    private fun markAllCurrentExitsSeen(context: Context) = synchronized(harvestLock) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@synchronized
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@synchronized
        val exits = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 40)
        }.getOrNull() ?: return@synchronized
        val seenFile = File(logsDir(context), "seen_exits.txt")
        synchronized(lock) {
            val seen = runCatching {
                if (seenFile.isFile) seenFile.readLines().toMutableSet() else mutableSetOf()
            }.getOrDefault(mutableSetOf())
            for (info in exits) {
                seen += "${info.pid}@${info.timestamp}"
            }
            if (seen.isNotEmpty()) {
                runCatching { seenFile.writeText(seen.toList().takeLast(250).joinToString("\n") + "\n") }
            }
        }
    }

    fun clearRuntimeLog(context: Context? = null) {
        synchronized(lock) {
            truncateFileZero(runtimeLogFile(context))
        }
    }

    fun clearCrashLog(context: Context? = null) {
        if (context != null) runCatching { markAllCurrentExitsSeen(context) }
        synchronized(lock) {
            truncateFileZero(crashLogFile(context))
        }
    }

    fun clearAllLogs(context: Context? = null) {
        if (context != null) runCatching { markAllCurrentExitsSeen(context) }
        synchronized(lock) {
            truncateFileZero(crashLogFile(context))
            truncateFileZero(runtimeLogFile(context))
        }
    }

    fun clearLog(context: Context, kind: LogKind) {
        when (kind) {
            LogKind.CRASH -> clearCrashLog(context)
            LogKind.RUNTIME -> clearRuntimeLog(context)
        }
    }

    fun exportToDownloads(context: Context, kind: LogKind): Result<String> =
        exportSingleToDownloads(context, isCrash = (kind == LogKind.CRASH))

    fun shareLogFile(context: Context, kind: LogKind): Result<Unit> =
        shareLogFile(context, isCrash = (kind == LogKind.CRASH))

    fun exportBothToDownloads(context: Context): Result<String> = runCatching {
        runCatching { harvestProcessExits(context) }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val runtimeContent = readRuntimeLog(context).ifBlank { "(No runtime debug events recorded yet)\n" }
        val crashContent = readCrashLog(context).ifBlank { "(No crashes captured yet)\n" }

        val rName = "paradox_runtime_debug_$stamp.txt"
        val cName = "paradox_crash_catcher_$stamp.txt"
        val cPath = saveTextToDownloads(context, cName, crashContent)
        val rPath = saveTextToDownloads(context, rName, runtimeContent)
        "Saved both .txt logs:\n• $cPath (${crashContent.length}B)\n• $rPath (${runtimeContent.length}B)"
    }

    fun exportSingleToDownloads(context: Context, isCrash: Boolean): Result<String> = runCatching {
        runCatching { harvestProcessExits(context) }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = if (isCrash) "paradox_crash_catcher_$stamp.txt" else "paradox_runtime_debug_$stamp.txt"
        val body = if (isCrash) {
            readCrashLog(context).ifBlank { "(No crashes captured yet)\n" }
        } else {
            readRuntimeLog(context).ifBlank { "(No runtime debug events recorded yet)\n" }
        }
        val saved = saveTextToDownloads(context, fileName, body)
        "$saved (${body.length}B)"
    }

    /**
     * Persists the guest package & label launched into :vp<slot> so that even if the process dies
     * instantly from a native signal (SIGSEGV/SIGABRT/SIGKILL/OOM) before Java code runs,
     * [harvestProcessExits] maps the dead PID back to the exact app name.
     */
    fun recordSlotLaunch(context: Context, slot: Int, guestPkg: String, guestLabel: String) {
        runCatching {
            val f = File(logsDir(context), "slot_$slot.meta")
            f.writeText("$guestPkg\n$guestLabel\n${System.currentTimeMillis()}\n")
        }
    }

    private fun readSlotMeta(context: Context, slot: Int): Triple<String, String, Long> = runCatching {
        val f = File(logsDir(context), "slot_$slot.meta")
        if (!f.isFile) return Triple("", "", 0L)
        val lines = f.readLines()
        val pkg = lines.getOrNull(0).orEmpty()
        val lbl = lines.getOrNull(1).orEmpty().ifBlank { pkg }
        val ts = lines.getOrNull(2)?.toLongOrNull() ?: 0L
        Triple(pkg, lbl, ts)
    }.getOrDefault(Triple("", "", 0L))

    enum class ExitClassification {
        CRASH,
        LOW_MEMORY,
        INTENTIONAL_CLEANUP,
    }

    const val LOW_MEMORY_LABEL = "LOW_MEMORY - too many VPs open"

    internal fun classifyProcessExit(reason: Int, isIntentionalKill: Boolean): ExitClassification = when {
        isIntentionalKill || reason == 10 /* ApplicationExitInfo.REASON_USER_REQUESTED */ ->
            ExitClassification.INTENTIONAL_CLEANUP
        reason == 3 /* ApplicationExitInfo.REASON_LOW_MEMORY */ ->
            ExitClassification.LOW_MEMORY
        else ->
            ExitClassification.CRASH
    }

    /**
     * Records a host-initiated `:vp*` termination (such as closing the previous guest slot on a new
     * launch) so [harvestProcessExits] logs it as clean slot lifecycle rather than a SIGKILL crash.
     */
    fun markIntentionalKill(context: Context, pid: Int, slot: Int, reason: String = "new_launch") {
        if (pid <= 0) return
        val f = File(logsDir(context), "host_killed_pids.txt")
        synchronized(lock) {
            runCatching {
                val existing = if (f.isFile) f.readLines().filter { it.isNotBlank() }.toMutableList() else mutableListOf()
                existing += pid.toString()
                f.writeText(existing.takeLast(120).joinToString("\n") + "\n")
            }
        }
        log("SLOT_CLEANUP", "Terminating previous :vp$slot pid=$pid (reason=$reason)", context)
    }

    private fun readIntentionalKillPids(context: Context): Set<Int> {
        val f = File(logsDir(context), "host_killed_pids.txt")
        return synchronized(lock) {
            runCatching {
                if (f.isFile) f.readLines().mapNotNull { it.trim().toIntOrNull() }.toSet() else emptySet()
            }.getOrDefault(emptySet())
        }
    }

    /**
     * Android 11-16 Native & Silent-Exit Crash Harvester.
     *
     * Queries ActivityManager.getHistoricalProcessExitReasons() for :vp0..:vp3 so native crashes
     * (SIGSEGV, SIGABRT, SIGBUS, SIGKILL) and ANRs that bypass Java's UncaughtExceptionHandler are
     * captured with full tombstone backtraces.
     *
     * LOW_MEMORY kills are logged to runtime debug as "LOW_MEMORY - too many VPs open" and are
     * NOT classified as crashes in crash_catcher.txt.
     */
    fun harvestProcessExits(context: Context): Int = synchronized(harvestLock) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@synchronized 0
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@synchronized 0
        val exits = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 25)
        }.getOrNull() ?: return@synchronized 0
        if (exits.isEmpty()) return@synchronized 0

        val seenFile = File(logsDir(context), "seen_exits.txt")
        val seen = synchronized(lock) {
            runCatching {
                if (seenFile.isFile) seenFile.readLines().toMutableSet() else mutableSetOf()
            }.getOrDefault(mutableSetOf())
        }
        val intentionalKills = readIntentionalKillPids(context)

        var newlyRecorded = 0
        val ordered = exits.sortedBy { it.timestamp }
        for (info in ordered) {
            val proc = info.processName.orEmpty()
            val slotMatch = Regex(":vp(\\d+)$").find(proc) ?: continue
            val slot = slotMatch.groupValues[1].toIntOrNull() ?: continue
            val key = "${info.pid}@${info.timestamp}"
            if (key in seen) continue
            seen += key

            val reason = info.reason
            val classification = classifyProcessExit(reason, info.pid in intentionalKills)
            val (rawGuestPkg, rawGuestLabel, slotLaunchTs) = readSlotMeta(context, slot)
            // Guard against stale historical exits from an earlier app getting mislabeled
            // after a newer app took over the same :vp<slot>.
            val isStaleExit = slotLaunchTs > 0L && info.timestamp in 1L until (slotLaunchTs - 3_000L)
            val guestPkg = if (isStaleExit) "previous.vp$slot" else rawGuestPkg
            val guestLabel = if (isStaleExit) "Previous :vp$slot process" else rawGuestLabel
            val reasonStr = formatExitReason(reason)
            val sigStr = formatPosixSignal(info.status)
            val pssMb = info.pss / 1024L
            val rssMb = info.rss / 1024L
            val desc = info.description.orEmpty().trim()
            val tsStr = synchronized(timeFmt) { timeFmt.format(Date(info.timestamp)) }

            if (classification == ExitClassification.INTENTIONAL_CLEANUP) {
                log(
                    "SLOT_CLEANUP",
                    "Closed previous :vp$slot pid=${info.pid} app=${guestLabel.ifBlank { "?" }}($guestPkg) cleanly",
                    context,
                )
                continue
            }

            if (classification == ExitClassification.LOW_MEMORY) {
                log(
                    "LOW_MEMORY",
                    "$LOW_MEMORY_LABEL | slot=:vp$slot pid=${info.pid} app=${guestLabel.ifBlank { "?" }}($guestPkg) pss=${pssMb}MB rss=${rssMb}MB",
                    context,
                )
                continue
            }

            val rawBytes = runCatching {
                info.traceInputStream?.use { inp ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    while (total < 4 * 1024 * 1024) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                        total += n
                    }
                    baos.toByteArray()
                }
            }.getOrNull() ?: ByteArray(0)
            val traceSummary = decodeTombstoneBytes(rawBytes)

            val diag = when (reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> describeNativeCrash(traceSummary, sigStr)
                ApplicationExitInfo.REASON_ANR ->
                    "App Not Responding (ANR) inside :vp$slot."
                ApplicationExitInfo.REASON_SIGNALED -> {
                    // m45: do not present a guess as a diagnosis. ApplicationExitInfo reports
                    // pss/rss as 0 when it has no memory sample for a short-lived process — the
                    // "OOM" claim used to be printed on zero data.
                    val memKnown = info.pss > 0L || info.rss > 0L
                    if (memKnown) {
                        "Process killed by a signal ($sigStr). Memory was sampled " +
                            "(PSS=${pssMb}MB RSS=${rssMb}MB), so an LMK/OOM kill is plausible."
                    } else {
                        "Process killed by a signal ($sigStr) — no memory sample was available " +
                            "from ActivityManager, so OOM cannot be assumed. Common causes: the guest " +
                            "or its anti-tamper watchdog called Process.killProcess(), or an " +
                            "uncaught exception in :vp$slot took the process down shortly before."
                    }
                }
                ApplicationExitInfo.REASON_EXIT_SELF ->
                    "Guest app called System.exit(${info.status}) / Process.killProcess() on itself (often integrity/anti-clone check)."
                else ->
                    "Process exited unexpectedly ($reasonStr, status=${info.status} / $sigStr)."
            }

            val summaryLine = "slot=:vp$slot pid=${info.pid} app=${guestLabel.ifBlank { "?" }}($guestPkg) reason=$reasonStr status=${info.status}($sigStr) pss=${pssMb}MB rss=${rssMb}MB desc='$desc'"
            log("NATIVE_EXIT", summaryLine, context)

            val crashEntry = buildString {
                append("================================================================\n")
                append("CRASH TIME : $tsStr (OS ApplicationExitInfo)\n")
                append("PROCESS    : vp$slot (pid=${info.pid}, Android ${Build.VERSION.RELEASE} / api=${Build.VERSION.SDK_INT}, device=${Build.MANUFACTURER} ${Build.MODEL})\n")
                append("APP        : ${guestLabel.ifBlank { "Unknown" }} (${guestPkg.ifBlank { "unknown" }})\n")
                append("STAGE      : OS Native/Process Exit ($reasonStr / $sigStr)\n")
                append("DIAGNOSIS  : $diag\n")
                append("MEMORY     : PSS=${pssMb}MB  RSS=${rssMb}MB\n")
                if (desc.isNotBlank()) append("OS DESC    : $desc\n")
                if (traceSummary.isNotBlank()) {
                    append("--- NATIVE TOMBSTONE / EXIT TRACE ---\n")
                    append(traceSummary.trimEnd()).append('\n')
                } else {
                    append("--- NATIVE TOMBSTONE / EXIT TRACE ---\n")
                    append("(Android did not attach a trace stream for $reasonStr; check OS DESC & signal above)\n")
                    // m45: no tombstone from Android — fall back to the breadcrumb the guest-side
                    // abort hook flushed to disk before this process died.
                    val breadcrumb = readRecentBreadcrumb(context, guestPkg, info.timestamp)
                    if (breadcrumb.isNotBlank()) {
                        append("--- GUEST ABORT BREADCRUMB (recorded in-process before death) ---\n")
                        append(breadcrumb.trimEnd()).append('\n')
                    } else {
                        append("(No in-process abort breadcrumb was recorded — the process was")
                        append(" killed without running the guest abort hook, e.g. LMK, or a")
                        append(" native abort before hooks were installed.)\n")
                    }
                }
                append("================================================================\n\n")
            }
            appendSafe(crashLogFile(context), crashEntry)
            newlyRecorded++
        }

        if (seen.isNotEmpty()) {
            synchronized(lock) {
                runCatching {
                    seenFile.writeText(seen.toList().takeLast(200).joinToString("\n") + "\n")
                }
            }
        }
        newlyRecorded
    }

    /**
     * m45: True when [t] is (or wraps) a JDK reflection failure caused by a null/obfuscated
     * member name — the signature of a guest that rewrote its own class/field names in memory
     * (VMP virtualisation, e.g. PairIP `vmencryption`, DexGuard, Jiagu) while ART still holds the
     * ORIGINAL names in its dex metadata.
     *
     * Observed (Zombie Catchers, 2026-12-03 00:08:08, Firebase Blocking Thread #2):
     *   `sp.<clinit>` -> `AtomicIntegerFieldUpdater.newUpdater(...)` ->
     *   `RuntimeException: java.lang.NullPointerException: name == null`
     *   caused by `Class.getDeclaredField(null)`.
     *
     * A VM cannot repair that mismatch for the guest, but it MUST NOT swallow it: on a background
     * thread it is non-fatal, and the real reason a PairIP/licensed game hangs on its splash
     * screen is usually the untouched initialisation the exception aborted.
     */
    internal fun isObfuscatedMemberNameFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        var guard = 0
        while (cur != null && guard++ < 15) {
            if (cur is NoSuchFieldException || cur is NullPointerException) {
                val msg = cur.message.orEmpty()
                if (msg.contains("name == null") || msg.startsWith("No field ")) return true
            }
            if (cur is ExceptionInInitializerError || cur is NoClassDefFoundError) {
                val detail = cur.cause?.message.orEmpty()
                if (detail.contains("name == null")) return true
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
        }
        return false
    }

    /**
     * m46: True when [t] is an `UnsatisfiedLinkError`/`NoClassDefFoundError` raised from a guest
     * class whose name is a packer's obfuscated short form (`l.֫ۢ`, `l.۠۫۬`, `a.b.c`).
     *
     * That combination — a non-nameable class plus "No implementation found" — is the signature of
     * an ACF-encrypted app, not of a missing library: the file exists but the loader that would
     * have registered the natives never ran. Distinguishing the two is the whole point, because
     * the remedies are opposite (fix load order vs. install the right ABI split).
     */
    internal fun isAcfEncryptedNativeFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        var guard = 0
        var sawLinkError = false
        while (cur != null && guard++ < 15) {
            if (cur is UnsatisfiedLinkError || cur is NoClassDefFoundError) sawLinkError = true
            val traceTarget = cur.stackTrace.firstOrNull()?.className.orEmpty()
            val msgRefsMangledClass = (cur.message.orEmpty().contains("No implementation found")) ||
                Regex("(Java|l)_[0-9a-fA-F_]{4,}").containsMatchIn(cur.message.orEmpty())
            val mangledFrame = traceTarget.isNotEmpty() && isMangledClassToken(traceTarget)
            if ((cur is UnsatisfiedLinkError) && (msgRefsMangledClass || mangledFrame)) return true
            val next = cur.cause
            if (next === cur) break
            cur = next
        }
        // NoClassDefFoundError alone is too common (guest VMP class rewrites look similar), so it
        // only counts when a mangled/native message is also present.
        return sawLinkError && Regex("(Java|l)_[0-9a-fA-F_]{4,}").containsMatchIn(t.message.orEmpty())
    }

    /**
     * m46: walks the whole throwable chain (not only the root) looking for [needle] in any message.
     * Needed because `rootCause()` lands on the innermost cause while some SDK messages — e.g.
     * kotlinx.coroutines' `handleFatalException` wrapper — only exist on the OUTER throwable.
     */
    internal fun throwableChainMentions(t: Throwable, needle: String): Boolean {
        var cur: Throwable? = t
        var guard = 0
        val target = needle.lowercase(Locale.US)
        while (cur != null && guard++ < 15) {
            if (cur.message.orEmpty().lowercase(Locale.US).contains(target)) return true
            val next = cur.cause
            if (next === cur) break
            cur = next
        }
        return false
    }

    /** Packer-obfuscated class tokens are 1-2 ASCII chars plus non-ASCII (or simply 1-3 chars). */    /** Packer-obfuscated class tokens are 1-2 ASCII chars plus non-ASCII (or simply 1-3 chars). */
    internal fun isMangledClassToken(className: String): Boolean {
        if (className.isEmpty()) return false
        val simple = className.substringAfterLast('.', className)
        if (simple.length > 3) return false
        // Any non-ASCII code point in the class name == name mangling by a packer.
        return simple.any { it.code > 0x7F } || simple.length <= 2
    }

    /**
     * m45: Cheap "deobfuscated stack frame" heuristic, used to decide whether a crash entry needs
     * the R8-map-id hint below. R8/ProGuard-with-mapping guests ship frames like
     * `dv1.n(r8-map-id-6740...:83)` instead of `com.example.Foo.bar(Foo.java:123)`.
     */
    internal fun hasMangledFrames(stackTrace: String): Boolean =
        stackTrace.contains("r8-map-id-") ||
            Regex("\\bat\\s+[a-z0-9]{1,3}\\.[a-zA-Z0-9$]{1,3}\\(").containsMatchIn(stackTrace)

    /**
     * Decodes an Android ApplicationExitInfo trace stream.
     * Supports BOTH Android 12-16 binary Protobuf tombstones (system/core/debuggerd/proto/tombstone.proto)
     * and plain-text ANR/tombstone dumps, locating the exact crashing thread (`tid`) & backtrace.
     */
    internal fun decodeTombstoneBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val looksBinaryProto = bytes.take(64).any { b ->
            val u = b.toInt() and 0xFF
            u < 0x09 || (u in 0x0E..0x1F)
        }
        if (looksBinaryProto) {
            val decoded = runCatching { decodeProtobufTombstone(bytes) }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }
        return extractTombstoneSummary(String(bytes, Charsets.UTF_8))
    }

    private class ProtoReader(private val data: ByteArray, private var pos: Int, private val end: Int) {
        fun hasMore(): Boolean = pos < end
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
            return res
        }
        fun readLengthDelimited(): Pair<Int, Int> {
            val len = readVarint().toInt().coerceAtLeast(0)
            val start = pos
            val stop = (start + len).coerceAtMost(end)
            pos = stop
            return start to stop
        }
        fun readString(): String {
            val (s, e) = readLengthDelimited()
            return String(data, s, e - s, Charsets.UTF_8)
        }
        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(end)
                2 -> readLengthDelimited()
                5 -> pos = (pos + 4).coerceAtMost(end)
                else -> pos = end
            }
        }
    }

    private fun decodeProtobufTombstone(bytes: ByteArray): String {
        val r = ProtoReader(bytes, 0, bytes.size)
        var arch = -1
        var fingerprint = ""
        var pid = 0
        var crashTid = 0
        var sigNum = 0
        var sigName = ""
        var sigCode = 0
        var sigCodeName = ""
        var hasFaultAddr = false
        var faultAddr = 0L
        var abortMsg = ""
        val causes = ArrayList<String>()
        val cmdLine = ArrayList<String>()

        data class Frame(val relPc: Long, val func: String, val funcOff: Long, val file: String)
        data class ThreadInfo(val tid: Int, val name: String, val frames: List<Frame>)

        var crashThread: ThreadInfo? = null
        var firstInterestingThread: ThreadInfo? = null

        fun parseThread(start: Int, stop: Int): ThreadInfo {
            val tr = ProtoReader(bytes, start, stop)
            var tId = 0
            var tName = ""
            val frames = ArrayList<Frame>()
            while (tr.hasMore()) {
                val tag = tr.readVarint().toInt()
                val field = tag ushr 3
                val wt = tag and 7
                when {
                    field == 1 && wt == 0 -> tId = tr.readVarint().toInt()
                    field == 2 && wt == 2 -> tName = tr.readString()
                    field == 4 && wt == 2 -> {
                        val (fs, fe) = tr.readLengthDelimited()
                        val fr = ProtoReader(bytes, fs, fe)
                        var relPc = 0L
                        var fn = ""
                        var fOff = 0L
                        var file = ""
                        while (fr.hasMore()) {
                            val fTag = fr.readVarint().toInt()
                            val ff = fTag ushr 3
                            val fwt = fTag and 7
                            when {
                                ff == 1 && fwt == 0 -> relPc = fr.readVarint()
                                ff == 4 && fwt == 2 -> fn = fr.readString()
                                ff == 5 && fwt == 0 -> fOff = fr.readVarint()
                                ff == 6 && fwt == 2 -> file = fr.readString()
                                else -> fr.skip(fwt)
                            }
                        }
                        if (frames.size < 30) frames += Frame(relPc, fn, fOff, file)
                    }
                    else -> tr.skip(wt)
                }
            }
            return ThreadInfo(tId, tName, frames)
        }

        while (r.hasMore()) {
            val tag = r.readVarint().toInt()
            if (tag == 0) break
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 0 -> arch = r.readVarint().toInt()
                field == 2 && wt == 2 -> fingerprint = r.readString()
                field == 5 && wt == 0 -> pid = r.readVarint().toInt()
                field == 6 && wt == 0 -> crashTid = r.readVarint().toInt()
                field == 9 && wt == 2 -> if (cmdLine.size < 4) cmdLine += r.readString()
                field == 10 && wt == 2 -> {
                    val (ss, se) = r.readLengthDelimited()
                    val sr = ProtoReader(bytes, ss, se)
                    while (sr.hasMore()) {
                        val st = sr.readVarint().toInt()
                        val sf = st ushr 3
                        val swt = st and 7
                        when {
                            sf == 1 && swt == 0 -> sigNum = sr.readVarint().toInt()
                            sf == 2 && swt == 2 -> sigName = sr.readString()
                            sf == 3 && swt == 0 -> sigCode = sr.readVarint().toInt()
                            sf == 4 && swt == 2 -> sigCodeName = sr.readString()
                            sf == 8 && swt == 0 -> hasFaultAddr = sr.readVarint() != 0L
                            sf == 9 && swt == 0 -> faultAddr = sr.readVarint()
                            else -> sr.skip(swt)
                        }
                    }
                }
                field == 14 && wt == 2 -> abortMsg = r.readString()
                field == 15 && wt == 2 -> {
                    val (cs, ce) = r.readLengthDelimited()
                    val cr = ProtoReader(bytes, cs, ce)
                    while (cr.hasMore()) {
                        val ct = cr.readVarint().toInt()
                        if ((ct ushr 3) == 1 && (ct and 7) == 2) causes += cr.readString()
                        else cr.skip(ct and 7)
                    }
                }
                field == 16 && wt == 2 -> {
                    // map<uint32, Thread>: field 1 = key (tid), field 2 = Thread message
                    val (es, ee) = r.readLengthDelimited()
                    val er = ProtoReader(bytes, es, ee)
                    var mapKey = -1
                    var valStart = -1
                    var valStop = -1
                    while (er.hasMore()) {
                        val et = er.readVarint().toInt()
                        val ef = et ushr 3
                        val ewt = et and 7
                        when {
                            ef == 1 && ewt == 0 -> mapKey = er.readVarint().toInt()
                            ef == 2 && ewt == 2 -> {
                                val (vs, ve) = er.readLengthDelimited()
                                valStart = vs
                                valStop = ve
                            }
                            else -> er.skip(ewt)
                        }
                    }
                    if (valStart >= 0 && (mapKey == crashTid || crashThread == null)) {
                        val isTarget = (crashTid > 0 && mapKey == crashTid)
                        if (isTarget || firstInterestingThread == null) {
                            val parsed = parseThread(valStart, valStop)
                            if (isTarget) {
                                crashThread = parsed
                            } else if (firstInterestingThread == null && parsed.frames.any {
                                    !it.file.endsWith("/libc.so") && it.func != "syscall" && it.func != "__epoll_pwait"
                                }
                            ) {
                                firstInterestingThread = parsed
                            }
                        }
                    }
                }
                else -> r.skip(wt)
            }
        }

        if (sigNum == 0 && abortMsg.isBlank() && crashThread == null && fingerprint.isBlank()) return ""
        val archName = when (arch) {
            0 -> "arm"
            1 -> "arm64"
            2 -> "x86"
            3 -> "x86_64"
            4 -> "riscv64"
            else -> "arch=$arch"
        }
        val chosen = crashThread ?: firstInterestingThread
        return buildString {
            if (fingerprint.isNotBlank()) append("Build fingerprint: '$fingerprint'\n")
            append("ABI: '$archName' | pid: $pid, tid: $crashTid")
            if (chosen != null && chosen.name.isNotBlank()) append(", name: ${chosen.name}")
            if (cmdLine.isNotEmpty()) append(" >>> ${cmdLine.joinToString(" ")} <<<")
            append('\n')
            if (sigNum != 0 || sigName.isNotBlank()) {
                append("signal $sigNum (${sigName.ifBlank { formatPosixSignal(sigNum) }}), code $sigCode ($sigCodeName)")
                if (hasFaultAddr) append(", fault addr 0x%016x".format(faultAddr))
                append('\n')
            }
            if (abortMsg.isNotBlank()) append("Abort message: '$abortMsg'\n")
            for (c in causes) {
                if (c.isNotBlank()) append("Cause: $c\n")
            }
            if (chosen != null && chosen.frames.isNotEmpty()) {
                append("backtrace (tid=${chosen.tid} '${chosen.name}'):\n")
                chosen.frames.forEachIndexed { idx, f ->
                    val fnPart = if (f.func.isNotBlank()) {
                        if (f.funcOff > 0L) " (${f.func}+${f.funcOff})" else " (${f.func})"
                    } else ""
                    append("  #%02d pc %016x  %s%s\n".format(idx, f.relPc, f.file.ifBlank { "<unknown>" }, fnPart))
                }
            }
        }.trimEnd()
    }

    /**
     * m47: pure JVM-testable wording for a `REASON_CRASH_NATIVE` exit.
     *
     * The single most misleading native crash a VM can produce: a stub binder whose
     * `getInterfaceDescriptor()` is null makes the guest's own AIDL call abort inside ART
     * (`Parcel.writeInterfaceToken` is `LOG_ALWAYS_FATAL_IF(str == nullptr)`). The tombstone then
     * names only guest frames, so it reads as "the game's own code crashed" when in fact a binder
     * the VM handed over was malformed. Observed on Zombie Catchers, 2026-12-03 02:02:32 and
     * 02:02:42, on a thread called `GoogleApiHandler`.
     */
    /**
     * m48: in-process breadcrumb of the last binders this process handed to a guest. When a
     * `writeInterfaceToken` abort fires, the tombstone names only guest frames; this says which of
     * OUR binders was live at the time. Empty string when nothing was recorded (fresh process).
     */
    internal fun binderHandoffBreadcrumb(): String {
        val recent = runCatching { com.paradox.vm.vspace.BinderGuard.recentHandoffs() }.getOrDefault(emptyList())
        if (recent.isEmpty()) return ""
        return "\n\nBinders this process handed to the guest (newest last):\n" +
            recent.joinToString("\n") { "  - $it" }
    }

    internal fun describeNativeCrash(traceSummary: String, sigStr: String = "SIGABRT(6)"): String {
        val isNullDescriptorAbort = traceSummary.contains("writeInterfaceToken") ||
            traceSummary.contains("str == nullptr")
        return if (isNullDescriptorAbort) {
            "ART aborted the guest while marshalling a Binder call: a binder handed to the guest " +
                "had a null interface descriptor, so Parcel.writeInterfaceToken() hit " +
                "'Assertion failed: str == nullptr' and killed the process ($sigStr). This is a " +
                "VM-side binder defect, not a guest crash — the guest frames in the tombstone are " +
                "only the caller." + binderHandoffBreadcrumb()
        } else {
            "Native C/C++ crash ($sigStr) inside guest .so library or Android runtime (bypasses Java crash handler)."
        }
    }

    internal fun formatExitReason(reason: Int): String = when (reason) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH_JAVA"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    internal fun formatPosixSignal(status: Int): String = when (status) {
        0 -> "exit=0"
        4 -> "SIGILL(4)"
        5 -> "SIGTRAP(5)"
        6 -> "SIGABRT(6)"
        7 -> "SIGBUS(7)"
        8 -> "SIGFPE(8)"
        9 -> "SIGKILL(9)"
        11 -> "SIGSEGV(11)"
        13 -> "SIGPIPE(13)"
        15 -> "SIGTERM(15)"
        31 -> "SIGSYS(31)"
        else -> "status=$status"
    }

    internal fun extractTombstoneSummary(rawTrace: String): String {
        if (rawTrace.isBlank()) return ""
        val lines = rawTrace.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return ""
        val interesting = ArrayList<String>()
        var inBacktrace = false
        var btCount = 0
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("signal ") ||
                trimmed.startsWith("Abort message:") ||
                trimmed.startsWith("Cause:") ||
                trimmed.startsWith("pid:") ||
                trimmed.startsWith("Cmdline:") ||
                trimmed.startsWith("ABI:") ||
                trimmed.startsWith("Build fingerprint:") ||
                trimmed.startsWith("backtrace:")
            ) {
                interesting += line
                if (trimmed.startsWith("backtrace:")) {
                    inBacktrace = true
                    btCount = 0
                }
                continue
            }
            if (inBacktrace) {
                if (trimmed.startsWith("#") && btCount < 25) {
                    interesting += line
                    btCount++
                } else {
                    inBacktrace = false
                }
            }
        }
        val selected = if (interesting.size >= 3) interesting else lines.take(45)
        return selected.joinToString("\n").take(6000)
    }

    fun shareLogFile(context: Context, isCrash: Boolean): Result<Unit> = runCatching {
        val f = if (isCrash) crashLogFile(context) else runtimeLogFile(context)
        if (!f.isFile) f.writeText(if (isCrash) "(No crashes captured yet)\n" else "(No runtime events yet)\n")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, f.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun saveTextToDownloads(context: Context, fileName: String, content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val msResult = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ParadoxVM")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore.Downloads insert returned null")
                try {
                    resolver.openOutputStream(uri, "w")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: error("Could not open MediaStore stream for $fileName")
                    val done = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                "Downloads/ParadoxVM/$fileName"
            }
            if (msResult.isSuccess) return msResult.getOrThrow()
        }
        // Pre-Android 10 or OEM MediaStore fallback -> app-external Downloads/ParadoxVM
        val fallbackDir = runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ParadoxVM")
            } else {
                File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "ParadoxVM")
            }
        }.getOrElse { File(context.filesDir, "ParadoxVM") }.apply { mkdirs() }
        val outFile = File(fallbackDir, fileName)
        java.io.FileOutputStream(outFile, false).use { fos ->
            fos.write(bytes)
            fos.flush()
        }
        return outFile.absolutePath
    }

    fun rootCause(t: Throwable): Throwable {
        var cur = t
        var guard = 0
        while (cur.cause != null && cur.cause !== cur && guard++ < 15) {
            val next = cur.cause!!
            if (next.javaClass.name == "android.os.RemoteException" &&
                next.message?.startsWith("Remote stack trace") == true
            ) {
                break
            }
            cur = next
        }
        return cur
    }

    fun buildFriendlyHint(root: Throwable, outermost: Throwable = root): String {
        val msg = "${root.javaClass.simpleName}: ${root.message.orEmpty()}"
        val low = msg.lowercase(Locale.US)
        // m45: a null/obfuscated member name is NOT a GMS/Firebase package-UID rejection.
        // Substring rules must be ordered most-specific-first, so this check goes before the
        // "google"/"gms"/"play" bucket that used to mislabel Zombie Catchers' PairIP crash.
        if (isObfuscatedMemberNameFailure(root)) {
            return "Guest class was rewritten in memory while ART still holds the original " +
                "dex names (VMP/anti-tamper such as PairIP vmencryption), so reflection failed " +
                "with a null/absent member name. On a background thread this is non-fatal; if the " +
                "app hangs on its splash screen, the initialisation it aborted is what never " +
                "completes.\n\n$msg"
        }
        // m46: kotlinx.coroutines only throws this exact message from handleFatalException, i.e. when
        // a dispatcher task failed in a way the machinery cannot propagate. Paired with a
        // ClassCastException between two guest-internal types it means the guest's own coroutine
        // state was corrupted by its VMP class rewrite — unrecoverable, and the reason the process
        // was gone 3s later (Zombie Catchers, 2026-12-03 00:54:24 -> 00:54:27).
        if (low.contains("fatal exception in coroutines machinery") || throwableChainMentions(outermost, "fatal exception in coroutines machinery")) {
            return "The guest's own coroutine dispatcher hit an unrecoverable state " +
                "(kotlinx.coroutines handleFatalException). The accompanying ClassCastException is " +
                "between two guest-internal types, which is consistent with the app redefining its " +
                "own classes in memory (PairIP/vmencryption). The VM cannot repair guest-internal " +
                "state, so the following SIGKILL is the consequence, not a separate fault.\n\n$msg"
        }
        // m46: a guest JNI failure whose class is an obfuscated short name (l.֫ۢ, l.۠۫۬) means the
        // library never bound — the ACF is encrypted and calls System.loadLibrary before the VM can
        // preload. Substring rules below would call it a missing ABI split and send the reader down
        // the wrong path (MT Manager, 2026-12-03 00:56:41).
        if (isAcfEncryptedNativeFailure(root)) {
            return "A packed/ACF-encrypted guest could not bind its native libraries: the " +
                "AppComponentFactory calls System.loadLibrary() from the static initialiser that " +
                "implements instantiateApplication, which runs before the VM preloads natives. " +
                "Every JNI method then aborts with 'No implementation found'. The .so files are " +
                "present — this is a load-order problem, not a missing ABI split.\n\n$msg"
        }
        return when {
            "unknown calling package name" in low || "google" in low || "gms" in low || "play" in low ->
                "Google Play Services / Firebase rejected the virtual package UID check.\n\n$msg"
            "classnotfoundexception" in low || "noclassdeffounderror" in low ->
                "Missing Java/Android class or shared framework library.\n\n$msg"
            "unsatisfiedlinkerror" in low || "dlopen failed" in low -> {
                val abiHint = VirtualSpaceRuntime.activeGuestAbiMismatch
                if (abiHint.isNotBlank()) {
                    "$abiHint\n\n$msg"
                } else {
                    "Missing or uninitialized native JNI library (.so) (e.g. 32-bit-only APK on 64-bit VM, or missing ABI split).\n\n$msg"
                }
            }
            "securityexception" in low || "calling package" in low || "verifycallingpackage" in low ->
                "Android blocked a protected system API / package UID check.\n\n$msg"
            "failed to resolve attribute" in low || "resources$" in low || "theme" in low || "inflate" in low || "notfoundexception" in low ->
                "Could not load an app resource, XML layout, or custom theme.\n\n$msg"
            "webview" in low ->
                "WebView multi-process initialization conflict.\n\n$msg"
            else ->
                "Guest app threw an exception inside Virtual Space.\n\n$msg"
        }
    }

    private fun captureRecentLogcatErrors(): String = runCatching {
        val proc = ProcessBuilder("/system/bin/logcat", "-d", "-t", "35", "AndroidRuntime:E", "ParadoxVSpace:W", "ParadoxVSpaceHooks:W", "libc:F", "*:S")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        out.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("---------") }
            .toList()
            .takeLast(20)
            .joinToString("\n")
    }.getOrDefault("")

    private fun appendSafe(file: File, text: String) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                if (file.isFile && file.length() > MAX_FILE_BYTES) {
                    val tail = file.readText().takeLast((MAX_FILE_BYTES / 2).toInt())
                    file.writeText("--- [Log rotated] ---\n$tail")
                }
                file.appendText(text, Charsets.UTF_8)
            }
        }
    }
}
