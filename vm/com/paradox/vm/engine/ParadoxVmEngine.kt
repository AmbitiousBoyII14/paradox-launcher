/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import com.paradox.vm.vspace.VirtualSpaceLauncher
import com.paradox.vm.vspace.VirtualSpaceRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile

class ParadoxVmEngine(private val context: Context) {

    private val nativeDir: File = File(context.applicationInfo.nativeLibraryDir)
    val vmdBin: File get() = File(nativeDir, "libparadox_vmd.so")
    val loaderBin: File get() = File(nativeDir, "libparadox_loader.so")
    val vbinderdBin: File get() = File(nativeDir, "libparadox_vbinderd.so")
    val guestFbBin: File get() = File(nativeDir, "libparadox_guest_fb.so")
    val servicemgrBin: File get() = File(nativeDir, "libparadox_servicemgr.so")
    val systemServerBin: File get() = File(nativeDir, "libparadox_system_server.so")

    private val vmsRootDir: File = File(context.filesDir, "vms").apply { mkdirs() }
    private val registryFile: File = File(vmsRootDir, "registry.json")
    private val activeGuiProcs = ConcurrentHashMap<String, Process>()

    fun instanceDir(id: String): File = File(vmsRootDir, id).apply {
        File(this, "rootfs").mkdirs()
        File(this, "run/s").mkdirs()
        File(this, "shared").mkdirs()
        File(this, "snapshots").mkdirs()
    }

    fun framebufferShmPath(id: String): String =
        File(instanceDir(id), "run/fb0.shm").absolutePath

    fun surfaceShmFile(id: String): File =
        File(instanceDir(id), "run/app_surface.shm")

    fun clipboardFile(id: String): File =
        File(instanceDir(id), "run/clipboard.txt")

    fun sharedDir(id: String): File =
        File(instanceDir(id), "shared").apply { mkdirs() }

    fun snapshotsDir(id: String): File =
        File(instanceDir(id), "snapshots").apply { mkdirs() }

    fun inputSocketPath(id: String): String =
        File(instanceDir(id), "run/s/paradox_input").absolutePath

    fun gpuSocketPath(id: String): String =
        File(instanceDir(id), "run/s/paradox_gpu").absolutePath

    fun vbinderSocketPath(id: String): String =
        File(instanceDir(id), "run/s/vbinder.sock").absolutePath

    fun bootLogFile(id: String): File = File(instanceDir(id), "run/boot.log")

    /** Extract CI-compiled GuestArtRuntime DEX jar into <rootfs>/system/framework/paradox_guest.jar (0444 read-only for Android 14 DCL) */
    fun installGuestArtDexAsset(id: String): Boolean {
        val fwDir = File(instanceDir(id), "rootfs/system/framework").apply { mkdirs() }
        val dst = File(fwDir, "paradox_guest.jar")
        val fwDst = File(fwDir, "paradox_android_fw.jar")
        val stamp = File(fwDir, ".paradox_guest_m7")
        return runCatching {
            if (dst.exists()) {
                dst.setWritable(true, false)
                dst.delete()
            }
            context.assets.open("paradox_guest.jar").use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
            dst.setReadable(true, false)
            dst.setWritable(false, false)

            // Milestone 7: Stage clean-room zero-JNI Android Activity/View framework DEX (0444)
            runCatching {
                if (fwDst.exists()) {
                    fwDst.setWritable(true, false)
                    fwDst.delete()
                }
                context.assets.open("paradox_android_fw.jar").use { inp ->
                    fwDst.outputStream().use { out -> inp.copyTo(out) }
                }
                fwDst.setReadable(true, false)
                fwDst.setWritable(false, false)
            }
            stamp.writeText("7.0\n")
            dst.isFile && dst.length() > 128
        }.getOrDefault(false)
    }

    // =========================================================================
    // Registry persistence (JSON)
    // =========================================================================
    fun loadInstances(): List<VmInstance> {
        val loaded = mutableListOf<VmInstance>()
        if (registryFile.isFile) {
            runCatching {
                val arr = JSONArray(registryFile.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    val rootfs = File(instanceDir(id), "rootfs")
                    val hasShell = File(rootfs, "bin/sh").exists() || File(rootfs, "bin/busybox").exists()
                    loaded += VmInstance(
                        id = id,
                        name = o.optString("name", "Paradox VM"),
                        romName = o.optString("romName", if (hasShell) "Installed Rootfs" else "Not Installed"),
                        romSha256 = o.optString("romSha256", ""),
                        rootfsReady = hasShell,
                        guestRootEnabled = o.optBoolean("guestRootEnabled", true),
                        displayWidth = o.optInt("displayWidth", 540),
                        displayHeight = o.optInt("displayHeight", 960),
                    )
                }
            }
        }
        if (loaded.isEmpty()) {
            val defaultVm = VmInstance(
                id = "vm_main",
                name = "Paradox VM #1",
                romName = "Not Installed",
                rootfsReady = false,
                guestRootEnabled = true,
            )
            instanceDir(defaultVm.id)
            loaded += defaultVm
            saveInstances(loaded)
        }
        return loaded
    }

    fun saveInstances(instances: List<VmInstance>) {
        val arr = JSONArray()
        for (vm in instances) {
            arr.put(
                JSONObject().apply {
                    put("id", vm.id)
                    put("name", vm.name)
                    put("romName", vm.romName)
                    put("romSha256", vm.romSha256)
                    put("guestRootEnabled", vm.guestRootEnabled)
                    put("displayWidth", vm.displayWidth)
                    put("displayHeight", vm.displayHeight)
                },
            )
        }
        registryFile.writeText(arr.toString(2))
    }

    fun createInstance(name: String): VmInstance {
        val id = "vm_" + UUID.randomUUID().toString().replace("-", "").take(8)
        instanceDir(id)
        return VmInstance(
            id = id,
            name = name.ifBlank { "Paradox VM" },
            guestRootEnabled = true,
        )
    }

    suspend fun deleteInstance(id: String) = withContext(Dispatchers.IO) {
        stopVm(id, force = true)
        VmRomManager.deleteRecursivelyNoFollow(File(vmsRootDir, id))
    }

    // =========================================================================
    // Native process runner with strict timeout & clean stdout/stderr capture
    // =========================================================================
    data class ProcResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val durationMs: Long,
    )

    private fun runNative(args: List<String>, timeoutSec: Long = 25): ProcResult {
        val start = System.currentTimeMillis()
        return try {
            val pb = ProcessBuilder(args)
            pb.environment()["LD_LIBRARY_PATH"] = nativeDir.absolutePath
            val proc = pb.start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val tOut = Thread {
                runCatching { proc.inputStream.bufferedReader().use { outBuf.append(it.readText()) } }
            }.apply { start() }
            val tErr = Thread {
                runCatching { proc.errorStream.bufferedReader().use { errBuf.append(it.readText()) } }
            }.apply { start() }

            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                tOut.join(500)
                tErr.join(500)
                return ProcResult(
                    exitCode = 124,
                    stdout = outBuf.toString(),
                    stderr = errBuf.toString() + "\n[Timed out after ${timeoutSec}s]",
                    durationMs = System.currentTimeMillis() - start,
                )
            }
            tOut.join(1500)
            tErr.join(1500)
            ProcResult(
                exitCode = proc.exitValue(),
                stdout = outBuf.toString(),
                stderr = errBuf.toString(),
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            ProcResult(
                exitCode = -1,
                stdout = "",
                stderr = t.message ?: t.javaClass.simpleName,
                durationMs = System.currentTimeMillis() - start,
            )
        }
    }

    // =========================================================================
    // Host Probe & VM Lifecycle
    // =========================================================================
    suspend fun probeHost(): VmHostCapabilities = withContext(Dispatchers.IO) {
        if (!vmdBin.isFile) {
            return@withContext VmHostCapabilities(
                arch = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
                probeError = "libparadox_vmd.so missing in ${nativeDir.absolutePath}",
            )
        }
        val res = runNative(
            listOf(
                vmdBin.absolutePath, "probe",
                "--loader", loaderBin.absolutePath,
                "--vbinderd", vbinderdBin.absolutePath,
                "--guest-fb", guestFbBin.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
            ),
            timeoutSec = 10,
        )
        val err = if (res.exitCode != 0) "probe rc=${res.exitCode}: ${res.stderr.trim()}" else null
        VmProbeParser.parseHostCapabilities(res.stdout, err)
    }

    suspend fun installPresetRom(
        vm: VmInstance,
        preset: VmRomPreset,
        onProgress: (Float, String) -> Unit,
    ): VmInstance = withContext(Dispatchers.IO) {
        stopVm(vm.id, force = true)
        val archive = VmRomManager.downloadPreset(context, preset, onProgress)
        val rootfs = File(instanceDir(vm.id), "rootfs")
        VmRomManager.extractTarGzToRootfs(archive, rootfs, onProgress)
        vm.copy(
            romName = preset.title,
            romSha256 = preset.sha256,
            rootfsReady = true,
            status = VmStatus.STOPPED,
            lastError = null,
        )
    }

    suspend fun installLocalRom(
        vm: VmInstance,
        uri: Uri,
        displayName: String,
        onProgress: (Float, String) -> Unit,
    ): VmInstance = withContext(Dispatchers.IO) {
        stopVm(vm.id, force = true)
        val (archive, sha) = VmRomManager.copyUriToCache(context, uri, displayName, onProgress)
        val rootfs = File(instanceDir(vm.id), "rootfs")
        VmRomManager.extractTarGzToRootfs(archive, rootfs, onProgress)
        vm.copy(
            romName = displayName.ifBlank { "Local Rootfs" },
            romSha256 = sha,
            rootfsReady = true,
            status = VmStatus.STOPPED,
            lastError = null,
        )
    }

    suspend fun saveCachedRomToDownloads(arch: String): String = withContext(Dispatchers.IO) {
        val preset = VmRomManager.recommendedPresetForArch(arch)
        val cached = VmRomManager.cachedPresetFile(context, preset)
        val target = if (cached.isFile) {
            cached
        } else {
            VmRomManager.romCacheDir(context).listFiles()
                ?.firstOrNull { it.isFile && (it.name.endsWith(".tar.gz") || it.name.endsWith(".tgz")) }
                ?: error("Download or import a ROM first before saving to Downloads")
        }
        VmRomManager.saveCachedRomToDownloads(context, target)
    }

    suspend fun bootVm(vm: VmInstance): VmInstance = withContext(Dispatchers.IO) {
        val dir = instanceDir(vm.id)
        val fbPath = framebufferShmPath(vm.id)
        VmFramebufferBridge.initFramebuffer(fbPath, vm.displayWidth, vm.displayHeight)
        installGuestArtDexAsset(vm.id)

        val res = runNative(
            listOf(
                vmdBin.absolutePath, "boot-rootless",
                "--id", vm.id,
                "--dir", dir.absolutePath,
                "--loader", loaderBin.absolutePath,
                "--vbinderd", vbinderdBin.absolutePath,
                "--guest-fb", guestFbBin.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
                "--guest-root", if (vm.guestRootEnabled) "1" else "0",
            ),
            timeoutSec = 25,
        )
        val parsed = VmProbeParser.parseBootResult(res.stdout)
        if (res.exitCode == 0 && parsed.booted) {
            vm.copy(
                status = VmStatus.RUNNING,
                pid = parsed.pid,
                vbinderRunning = parsed.vbinderPid > 0,
                vbinderPid = parsed.vbinderPid,
                servicemgrRunning = parsed.servicemgrPid > 0,
                servicemgrPid = parsed.servicemgrPid,
                systemServerRunning = parsed.systemServerPid > 0,
                systemServerPid = parsed.systemServerPid,
                compositorActive = parsed.compositorActive,
                rssKb = parsed.rssKb,
                guestOs = parsed.guestOs,
                lastError = null,
            )
        } else {
            val detail = (res.stderr.ifBlank { res.stdout }).trim().ifBlank { "boot rc=${res.exitCode}" }
            vm.copy(
                status = VmStatus.ERROR,
                pid = -1,
                vbinderRunning = false,
                vbinderPid = -1,
                servicemgrRunning = false,
                servicemgrPid = -1,
                systemServerRunning = false,
                systemServerPid = -1,
                compositorActive = false,
                rssKb = 0,
                lastError = detail,
            )
        }
    }

    suspend fun stopVm(id: String, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        stopGuestGuiApp(id)
        val dir = instanceDir(id)
        val args = mutableListOf(vmdBin.absolutePath, "stop", "--dir", dir.absolutePath)
        if (force) args += "--force"
        runNative(args, timeoutSec = 10).exitCode == 0
    }

    suspend fun resetVm(vm: VmInstance): VmInstance = withContext(Dispatchers.IO) {
        val dir = instanceDir(vm.id)
        runNative(listOf(vmdBin.absolutePath, "reset", "--dir", dir.absolutePath), timeoutSec = 15)
        vm.copy(
            romName = "Not Installed",
            romSha256 = "",
            rootfsReady = false,
            status = VmStatus.STOPPED,
            pid = -1,
            vbinderRunning = false,
            vbinderPid = -1,
            servicemgrRunning = false,
            servicemgrPid = -1,
            systemServerRunning = false,
            systemServerPid = -1,
            compositorActive = false,
            rssKb = 0,
            guestOs = "",
            lastError = null,
        )
    }

    suspend fun refreshStatus(vm: VmInstance): VmInstance = withContext(Dispatchers.IO) {
        val dir = instanceDir(vm.id)
        val res = runNative(listOf(vmdBin.absolutePath, "status", "--dir", dir.absolutePath), timeoutSec = 5)
        val st = VmProbeParser.parseStatus(res.stdout)
        val rootfs = File(dir, "rootfs")
        val hasShell = File(rootfs, "bin/sh").exists() || File(rootfs, "bin/busybox").exists()
        vm.copy(
            rootfsReady = hasShell,
            status = if (st.running) VmStatus.RUNNING else if (vm.status == VmStatus.ERROR) VmStatus.ERROR else VmStatus.STOPPED,
            pid = st.pid,
            vbinderRunning = st.vbinderRunning,
            vbinderPid = st.vbinderPid,
            servicemgrRunning = st.servicemgrRunning,
            servicemgrPid = st.servicemgrPid,
            systemServerRunning = st.systemServerRunning,
            systemServerPid = st.systemServerPid,
            rssKb = st.rssKb,
        )
    }

    suspend fun execShell(vm: VmInstance, command: String): VmShellEntry = withContext(Dispatchers.IO) {
        val dir = instanceDir(vm.id)
        if (!File(dir, "rootfs/system/framework/paradox_guest.jar").isFile ||
            !File(dir, "rootfs/system/framework/.paradox_guest_m5").isFile
        ) {
            installGuestArtDexAsset(vm.id)
        }
        val res = runNative(
            listOf(
                vmdBin.absolutePath, "exec-rootless",
                "--dir", dir.absolutePath,
                "--loader", loaderBin.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
                "--guest-root", if (vm.guestRootEnabled) "1" else "0",
                "--cmd", command,
            ),
            timeoutSec = 30,
        )
        var combined = buildString {
            if (res.stdout.isNotEmpty()) append(res.stdout)
            if (res.stderr.isNotEmpty()) {
                if (isNotEmpty() && !endsWith('\n')) append('\n')
                append(res.stderr)
            }
        }.trimEnd()
        // If an ART/dalvikvm64 command fails silently (ART writes fatal diagnostics to logd),
        // pull the latest dalvikvm64/art lines from host logcat outside ptrace (~30 ms).
        if (res.exitCode != 0 && combined.isBlank() && command.contains("art-run")) {
            val lc = runNative(
                listOf("/system/bin/logcat", "-d", "-t", "40", "-s", "dalvikvm64:W", "art:W", "linker:W"),
                timeoutSec = 3,
            )
            val tail = lc.stdout.lineSequence()
                .filter { it.isNotBlank() && !it.startsWith("---------") }
                .toList()
                .takeLast(10)
                .joinToString("\n")
            if (tail.isNotBlank()) combined = tail
        }
        VmShellEntry(
            id = System.nanoTime(),
            command = command,
            output = combined.ifEmpty { "(exit ${res.exitCode}, no output)" },
            exitCode = res.exitCode,
            durationMs = res.durationMs,
        )
    }

    suspend fun listProperties(vm: VmInstance): List<VmPropertyEntry> = withContext(Dispatchers.IO) {
        val dir = instanceDir(vm.id)
        val res = runNative(
            listOf(
                vmdBin.absolutePath, "props-list",
                "--dir", dir.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
                "--guest-root", if (vm.guestRootEnabled) "1" else "0",
            ),
            timeoutSec = 5,
        )
        if (res.exitCode == 0) VmProbeParser.parseProperties(res.stdout) else emptyList()
    }

    suspend fun setProperty(vmId: String, key: String, value: String): Boolean = withContext(Dispatchers.IO) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return@withContext false
        val dir = instanceDir(vmId)
        val res = runNative(
            listOf(
                vmdBin.absolutePath, "props-set",
                "--dir", dir.absolutePath,
                "--key", cleanKey,
                "--val", value.trim(),
            ),
            timeoutSec = 5,
        )
        res.exitCode == 0
    }

    suspend fun queryVbinder(vmId: String): VbinderStatus = withContext(Dispatchers.IO) {
        val sock = vbinderSocketPath(vmId)
        if (!File(sock).exists() || !vbinderdBin.isFile) {
            return@withContext VbinderStatus(online = false, error = "Boot VM to start per-instance vbinder broker")
        }
        val statsRes = runNative(listOf(vbinderdBin.absolutePath, "--stats", sock), timeoutSec = 5)
        if (statsRes.exitCode != 0) {
            return@withContext VbinderStatus(online = false, error = statsRes.stderr.trim().ifBlank { "Unavailable" })
        }
        val listRes = runNative(listOf(vbinderdBin.absolutePath, "--list", sock), timeoutSec = 5)
        val base = VmProbeParser.parseVbinderStats(statsRes.stdout, listRes.stdout)
        val handle0Out = if (base.contextMgrPid > 0 && servicemgrBin.isFile) {
            val h0Res = runNative(
                listOf(
                    vmdBin.absolutePath, "exec-elf-rootless",
                    "--dir", instanceDir(vmId).absolutePath,
                    "--loader", loaderBin.absolutePath,
                    "--elf", servicemgrBin.absolutePath,
                    "--guest-root", "1",
                    "--arg", "--list",
                ),
                timeoutSec = 6,
            )
            if (h0Res.exitCode == 0) h0Res.stdout else ""
        } else {
            ""
        }
        VmProbeParser.parseVbinderStats(statsRes.stdout, listRes.stdout, handle0Out)
    }

    suspend fun querySystemServer(vmId: String): SystemServerSnapshot = withContext(Dispatchers.IO) {
        val sock = vbinderSocketPath(vmId)
        if (!File(sock).exists() || !systemServerBin.isFile) {
            return@withContext SystemServerSnapshot(online = false, error = "Boot VM to start guest system_server")
        }
        val dumpRes = runNative(
            listOf(
                vmdBin.absolutePath, "exec-elf-rootless",
                "--dir", instanceDir(vmId).absolutePath,
                "--loader", loaderBin.absolutePath,
                "--elf", systemServerBin.absolutePath,
                "--guest-root", "1",
                "--arg", "--dumpsys",
                "--arg", "all",
            ),
            timeoutSec = 8,
        )
        if (dumpRes.exitCode != 0 || dumpRes.stdout.isBlank()) {
            return@withContext SystemServerSnapshot(
                online = false,
                error = (dumpRes.stderr + dumpRes.stdout).trim().ifBlank { "system_server unreachable" },
            )
        }
        val pkgRes = runNative(
            listOf(
                vmdBin.absolutePath, "exec-elf-rootless",
                "--dir", instanceDir(vmId).absolutePath,
                "--loader", loaderBin.absolutePath,
                "--elf", systemServerBin.absolutePath,
                "--guest-root", "1",
                "--arg", "--pm-list",
            ),
            timeoutSec = 6,
        )
        val psRes = runNative(
            listOf(
                vmdBin.absolutePath, "exec-elf-rootless",
                "--dir", instanceDir(vmId).absolutePath,
                "--loader", loaderBin.absolutePath,
                "--elf", systemServerBin.absolutePath,
                "--guest-root", "1",
                "--arg", "--am-ps",
            ),
            timeoutSec = 6,
        )
        val pkgs = pkgRes.stdout.lineSequence().map { it.trim() }.filter { it.startsWith("package:") }.toList()
        val procs = psRes.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        SystemServerSnapshot(
            online = true,
            dumpsys = dumpRes.stdout.trim(),
            packages = pkgs,
            processes = procs,
        )
    }

    // =========================================================================
    // 9-Layer Milestone 3 Verification Self-Test
    // =========================================================================
    suspend fun runFullSelfTest(vm: VmInstance): VmSelfTestReport = withContext(Dispatchers.IO) {
        val steps = mutableListOf<VmSelfTestStep>()
        var hostCaps = VmHostCapabilities()

        // Layer 1: Host Probe (all 7 native binaries + ptrace + W^X + dalvikvm64)
        run {
            val t0 = System.currentTimeMillis()
            hostCaps = probeHost()
            steps += VmSelfTestStep(
                index = 1,
                title = "Host Primitives (ptrace + W^X + 7 Native Binaries)",
                passed = hostCaps.isFullMilestone3Ready,
                detail = "${hostCaps.arch} • kernel ${hostCaps.kernel} • ptrace=${hostCaps.ptraceOk} • W^X=${hostCaps.execMemOk} • sys_srv=${hostCaps.systemServerPresent} • ART=${hostCaps.dalvikvm64Present}",
                durationMs = System.currentTimeMillis() - t0,
            )
        }

        // Layer 2: Userspace vbinder IPC Parcel Round-Trip
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!File(sock).exists()) {
                steps += VmSelfTestStep(
                    index = 2,
                    title = "Userspace vbinder IPC Broker",
                    passed = false,
                    detail = "Boot VM first so per-instance vbinder.sock is running",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val res = runNative(listOf(vbinderdBin.absolutePath, "--selftest", sock), timeoutSec = 8)
                val kv = VmProbeParser.parseKeyValues(res.stdout)
                val ok = res.exitCode == 0 && kv["selftest_ok"] == "1"
                steps += VmSelfTestStep(
                    index = 2,
                    title = "Userspace vbinder IPC Broker (ADD/GET/TRANSACT/REPLY)",
                    passed = ok,
                    detail = if (ok) {
                        "handle=${kv["handle"]} • ${kv["reply"]}"
                    } else {
                        "rc=${res.exitCode}: ${(res.stderr + res.stdout).trim()}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 3 & 4: Rootless ptrace + W^X ELF64 + uid=0 + stat st_uid=0 + /dev/binder v8 + AF_UNIX + fb0
        run {
            val t0 = System.currentTimeMillis()
            val dir = instanceDir(vm.id)
            val fbPath = framebufferShmPath(vm.id)
            if (!File(fbPath).exists()) {
                VmFramebufferBridge.initFramebuffer(fbPath, vm.displayWidth, vm.displayHeight)
            }
            val res = runNative(
                listOf(
                    vmdBin.absolutePath, "exec-elf-rootless",
                    "--dir", dir.absolutePath,
                    "--loader", loaderBin.absolutePath,
                    "--elf", guestFbBin.absolutePath,
                    "--guest-root", "1",
                    "--arg", "--once",
                ),
                timeoutSec = 12,
            )
            val parsed = VmProbeParser.parseGuestFbOnce(res.stdout)
            val uidStatBinderOk = res.exitCode == 0 && parsed.ok &&
                parsed.uid == 0 && parsed.statUid == 0 && parsed.binderVersion == 8
            val testSockFile = File(instanceDir(vm.id), "run/s/paradox_input_test")
            val fbAndSocketsOk = uidStatBinderOk && parsed.frame >= 1 && testSockFile.exists()
            testSockFile.delete()

            steps += VmSelfTestStep(
                index = 3,
                title = "Rootless ELF64 + uid=0/st_uid=0 + /dev/binder ABI v8",
                passed = uidStatBinderOk,
                detail = if (uidStatBinderOk) {
                    "uid=${parsed.uid} • st_uid=${parsed.statUid} • /dev/binder BINDER_VERSION=${parsed.binderVersion}"
                } else {
                    "rc=${res.exitCode}: ${(res.stderr + res.stdout).trim()}"
                },
                durationMs = System.currentTimeMillis() - t0,
            )

            steps += VmSelfTestStep(
                index = 4,
                title = "AF_UNIX Socket Virtualization + Shared-Memory fb0 Render",
                passed = fbAndSocketsOk,
                detail = if (fbAndSocketsOk) {
                    "fb0 frame=${parsed.frame} • vbinder_handle=${parsed.vbinderHandle} • live SurfaceFlinger preserved"
                } else {
                    "fb0/socket check failed (vbinder_handle=${parsed.vbinderHandle}, frame=${parsed.frame})"
                },
                durationMs = System.currentTimeMillis() - t0,
            )
        }

        // Layer 5: Guest Rootfs Shell + /sbin/su + Isolated Android Properties (getprop/setprop)
        run {
            val t0 = System.currentTimeMillis()
            if (!vm.rootfsReady) {
                steps += VmSelfTestStep(
                    index = 5,
                    title = "Guest Rootfs Shell + /sbin/su + Isolated getprop/setprop",
                    passed = false,
                    detail = "Install Alpine ARM64 rootfs first on Dashboard tab",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val entry = execShell(
                    vm,
                    "setprop paradox.selftest.ok m3 && echo \"UID=\$(id -u) SU=\$(/sbin/su -c 'id -u') OWNER=\$(stat -c %u /) SDK=\$(getprop ro.build.version.sdk) PROP=\$(getprop paradox.selftest.ok) ALL=\$(getprop | wc -l)\"",
                )
                val ok = entry.exitCode == 0 &&
                    entry.output.contains("UID=0") &&
                    entry.output.contains("SU=0") &&
                    entry.output.contains("OWNER=0") &&
                    entry.output.contains("SDK=34") &&
                    entry.output.contains("PROP=m3")
                steps += VmSelfTestStep(
                    index = 5,
                    title = "Guest Rootfs Shell + /sbin/su + Isolated getprop/setprop",
                    passed = ok,
                    detail = entry.output.lineSequence().firstOrNull().orEmpty(),
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 6: Real /dev/binder ioctl(BINDER_WRITE_READ) -> Handle 0 ServiceManager
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!File(sock).exists() || !servicemgrBin.isFile) {
                steps += VmSelfTestStep(
                    index = 6,
                    title = "/dev/binder ioctl(BINDER_WRITE_READ) → Handle 0 ServiceManager",
                    passed = false,
                    detail = "Boot VM first so Handle 0 ServiceManager is running",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val res = runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", servicemgrBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--selftest",
                    ),
                    timeoutSec = 10,
                )
                val parsed = VmProbeParser.parseBinderSelftest(res.stdout)
                val ok = res.exitCode == 0 && parsed.ok && parsed.version == 8 &&
                    parsed.ping.contains("SERVICEMANAGER_V8") && parsed.check.startsWith("FOUND:")
                steps += VmSelfTestStep(
                    index = 6,
                    title = "/dev/binder ioctl(BINDER_WRITE_READ) → Handle 0 ServiceManager",
                    passed = ok,
                    detail = if (ok) {
                        "v${parsed.version} • ${parsed.ping} • ${parsed.check}"
                    } else {
                        "rc=${res.exitCode}: ${(res.stderr + res.stdout).trim().ifBlank { "Boot VM to activate Handle 0" }}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 7 (NEW Milestone 3): Hardware EGL 1.4 / OpenGL ES 3.0 GPU Render Bridge Probe
        run {
            val t0 = System.currentTimeMillis()
            val gpu = VmFramebufferBridge.probeEglGles3()
            steps += VmSelfTestStep(
                index = 7,
                title = "Hardware EGL 1.4 / OpenGL ES 3.0 GPU Render Bridge",
                passed = gpu.gles3Ok,
                detail = if (gpu.gles3Ok) {
                    "${gpu.renderer} • ${gpu.version}"
                } else {
                    "Software fallback (${gpu.renderer.ifBlank { "EGL unavailable" }})"
                },
                durationMs = System.currentTimeMillis() - t0,
            )
        }

        // Layer 8 (Milestone 3/4): Guest system_server + zygote64 Multi-Service /dev/binder + SYS_CLONE Fork
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!File(sock).exists() || !systemServerBin.isFile) {
                steps += VmSelfTestStep(
                    index = 8,
                    title = "Guest system_server + zygote64 (/dev/binder + SYS_CLONE)",
                    passed = false,
                    detail = "Boot VM first so guest system_server is active",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val res = runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--selftest",
                    ),
                    timeoutSec = 12,
                )
                val parsed = VmProbeParser.parseSystemServerSelftest(res.stdout)
                val ok = res.exitCode == 0 && parsed.ok && parsed.handle > 0 &&
                    parsed.ping.contains("SYSTEM_SERVER_M") &&
                    parsed.zygote.startsWith("ZYGOTE_FORKED:") &&
                    parsed.amStart.startsWith("STARTED:")
                steps += VmSelfTestStep(
                    index = 8,
                    title = "Guest system_server + zygote64 (/dev/binder + SYS_CLONE)",
                    passed = ok,
                    detail = if (ok) {
                        "handle=${parsed.handle} • ${parsed.zygote} • ${parsed.amStart}"
                    } else {
                        "rc=${res.exitCode}: ${(res.stderr + res.stdout).trim().ifBlank { "Boot VM to start system_server" }}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 9 (Milestone 3/4): Android Bionic linker64 + Android 14 ART (dalvikvm64) DEX Execution
        run {
            val t0 = System.currentTimeMillis()
            if (!vm.rootfsReady) {
                steps += VmSelfTestStep(
                    index = 9,
                    title = "Android Bionic linker64 + ART (dalvikvm64) DEX Execution",
                    passed = false,
                    detail = "Install rootfs first on Dashboard tab",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else if (!hostCaps.bionicToyboxPresent) {
                steps += VmSelfTestStep(
                    index = 9,
                    title = "Android Bionic linker64 + ART (dalvikvm64) DEX Execution",
                    passed = false,
                    detail = "/system/bin/toybox not present on host",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                installGuestArtDexAsset(vm.id)
                val toyRes = execShell(vm, "/system/bin/toybox uname -s -m && /system/bin/toybox id -u")
                val toyOk = toyRes.exitCode == 0 &&
                    toyRes.output.contains("Linux") &&
                    toyRes.output.lineSequence().any { it.trim() == "0" }
                if (hostCaps.dalvikvm64Present) {
                    val artRes = execShell(vm, "art-run --selftest")
                    val parsedArt = VmProbeParser.parseArtSelftest(artRes.output)
                    val artOk = artRes.exitCode == 0 && parsedArt.ok && parsedArt.primes10k == 1229
                    steps += VmSelfTestStep(
                        index = 9,
                        title = "Android Bionic linker64 + ART (dalvikvm64) DEX Execution",
                        passed = toyOk && artOk,
                        detail = if (toyOk && artOk) {
                            "${parsedArt.vm} • ${parsedArt.guestModel} • primes=${parsedArt.primes10k} • sha=${parsedArt.sha256}"
                        } else {
                            "toybox=$toyOk • art_rc=${artRes.exitCode}: ${artRes.output.lineSequence().take(3).joinToString(" | ")}"
                        },
                        durationMs = System.currentTimeMillis() - t0,
                    )
                } else {
                    steps += VmSelfTestStep(
                        index = 9,
                        title = "Android Bionic linker64 + ART (dalvikvm64) DEX Execution",
                        passed = toyOk,
                        detail = "Bionic toybox OK (dalvikvm64 not on host): ${toyRes.output.replace('\n', ' ').trim()}",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
            }
        }

        // Layer 10 (NEW Milestone 4): Guest APK PackageManager (/dev/binder) + Multi-App ART Sandbox Persistence
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!vm.rootfsReady || !File(sock).exists() || !systemServerBin.isFile) {
                steps += VmSelfTestStep(
                    index = 10,
                    title = "Guest APK PackageManager + Multi-App ART Sandbox",
                    passed = false,
                    detail = "Install rootfs and boot VM first",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val pmRes = runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--pm-selftest",
                    ),
                    timeoutSec = 10,
                )
                val parsedPm = VmProbeParser.parsePmSandboxSelftest(pmRes.stdout)
                val pmOk = pmRes.exitCode == 0 && parsedPm.ok &&
                    parsedPm.install.startsWith("INSTALLED:") &&
                    parsedPm.info.startsWith("PKG_INFO:") &&
                    parsedPm.uninstall.startsWith("UNINSTALLED:")

                if (hostCaps.dalvikvm64Present) {
                    installGuestArtDexAsset(vm.id)
                    val appRes = execShell(
                        vm,
                        "art-run --app calc '(2026 * 4) + sqrt(144) - (3 ^ 2)' && art-run --app notes add M4_SANDBOX_OK",
                    )
                    val appOk = appRes.exitCode == 0 &&
                        appRes.output.contains("APP_CALC_OK") &&
                        appRes.output.contains("result=8107") &&
                        appRes.output.contains("APP_NOTES_OK")
                    steps += VmSelfTestStep(
                        index = 10,
                        title = "Guest APK PackageManager + Multi-App ART Sandbox",
                        passed = pmOk && appOk,
                        detail = if (pmOk && appOk) {
                            "PM ${parsedPm.install}/${parsedPm.uninstall} • calc=8107 • /data/data sandbox persisted"
                        } else {
                            "pmOk=$pmOk • appOk=$appOk (rc=${appRes.exitCode}): ${appRes.output.lineSequence().take(2).joinToString(" | ")}"
                        },
                        durationMs = System.currentTimeMillis() - t0,
                    )
                } else {
                    steps += VmSelfTestStep(
                        index = 10,
                        title = "Guest APK PackageManager + Multi-App ART Sandbox",
                        passed = pmOk,
                        detail = if (pmOk) {
                            "PM ${parsedPm.install} • ${parsedPm.uninstall}"
                        } else {
                            "pm_rc=${pmRes.exitCode}: ${(pmRes.stderr + pmRes.stdout).trim()}"
                        },
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
            }
        }

        // Layer 11 (NEW Milestone 5): Guest WindowManager Stack + Sample APK PathClassLoader Execution
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!vm.rootfsReady || !File(sock).exists() || !systemServerBin.isFile) {
                steps += VmSelfTestStep(
                    index = 11,
                    title = "Guest WindowManager Stack + Sample APK PathClassLoader",
                    passed = false,
                    detail = "Install rootfs and boot VM first",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val wmRes = runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--wm-selftest",
                    ),
                    timeoutSec = 10,
                )
                val parsedWm = VmProbeParser.parseWmSelftest(wmRes.stdout)
                val wmOk = wmRes.exitCode == 0 && parsedWm.ok &&
                    parsedWm.open.startsWith("WIN_OPENED:") &&
                    parsedWm.close.startsWith("WIN_CLOSED:")

                if (hostCaps.dalvikvm64Present) {
                    installGuestArtDexAsset(vm.id)
                    val stagedApk = stageSampleApkToGuestTmp(vm.id)
                    val apkRes = if (stagedApk) {
                        execShell(vm, "art-run --apk /tmp/paradox_sample_app.apk --exec m5probe")
                    } else {
                        VmShellEntry(0L, "", "Failed to stage assets/paradox_sample_app.apk", -1, 0L)
                    }
                    val apkOk = apkRes.exitCode == 0 &&
                        apkRes.output.contains("APK_DEX_LOAD_OK") &&
                        apkRes.output.contains("SAMPLE_APK_MAIN_OK") &&
                        apkRes.output.contains("fib30=832040") &&
                        apkRes.output.contains("APK_MAIN_EXEC_OK")
                    steps += VmSelfTestStep(
                        index = 11,
                        title = "Guest WindowManager Stack + Sample APK PathClassLoader",
                        passed = wmOk && apkOk,
                        detail = if (wmOk && apkOk) {
                            "WM ${parsedWm.open} • PathClassLoader executed com.paradox.sample (fib30=832040)"
                        } else {
                            "wmOk=$wmOk • apkOk=$apkOk (rc=${apkRes.exitCode}): ${apkRes.output.lineSequence().take(3).joinToString(" | ")}"
                        },
                        durationMs = System.currentTimeMillis() - t0,
                    )
                } else {
                    steps += VmSelfTestStep(
                        index = 11,
                        title = "Guest WindowManager Stack + Sample APK PathClassLoader",
                        passed = wmOk,
                        detail = if (wmOk) "WM ${parsedWm.open} • ${parsedWm.close}" else "wm_rc=${wmRes.exitCode}",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
            }
        }

        // Layer 12 (NEW Milestone 5): Zero-Copy ART GUI Surface (/dev/paradox_surface) + Shared/Clipboard Bridge
        run {
            val t0 = System.currentTimeMillis()
            if (!vm.rootfsReady || !surfaceShmFile(vm.id).isFile) {
                steps += VmSelfTestStep(
                    index = 12,
                    title = "ART GUI Surface (/dev/paradox_surface) + Shared/Clipboard Bridge",
                    passed = false,
                    detail = "Boot VM first to initialize /dev/paradox_surface",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else if (hostCaps.dalvikvm64Present) {
                installGuestArtDexAsset(vm.id)
                val guiRes = execShell(vm, "art-run --gui-probe")
                val ok = guiRes.exitCode == 0 &&
                    guiRes.output.contains("GUI_SURFACE_OK") &&
                    guiRes.output.contains("pixel_rw=OK") &&
                    guiRes.output.contains("shared=OK") &&
                    guiRes.output.contains("clipboard=OK")
                steps += VmSelfTestStep(
                    index = 12,
                    title = "ART GUI Surface (/dev/paradox_surface) + Shared/Clipboard Bridge",
                    passed = ok,
                    detail = if (ok) {
                        "540x850 zero-copy surface + /mnt/shared + /dev/paradox_clipboard verified"
                    } else {
                        "rc=${guiRes.exitCode}: ${guiRes.output.lineSequence().take(2).joinToString(" | ")}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val clipOk = pushHostClipboardToGuest(vm.id, "M5_CLIP_HOST") &&
                    readGuestClipboard(vm.id) == "M5_CLIP_HOST"
                val sfOk = surfaceShmFile(vm.id).length() >= 1840096L
                steps += VmSelfTestStep(
                    index = 12,
                    title = "ART GUI Surface (/dev/paradox_surface) + Shared/Clipboard Bridge",
                    passed = clipOk && sfOk,
                    detail = "surface=${surfaceShmFile(vm.id).length()}B • clipOk=$clipOk",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 13 (NEW Milestone 6): External Graphical APK (com.paradox.paint) + Keyboard Event Ring
        run {
            val t0 = System.currentTimeMillis()
            if (!vm.rootfsReady || !surfaceShmFile(vm.id).isFile) {
                steps += VmSelfTestStep(
                    index = 13,
                    title = "External Graphical APK (PathClassLoader) + Keyboard Bridge",
                    passed = false,
                    detail = "Boot VM first to initialize /dev/paradox_surface",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else if (hostCaps.dalvikvm64Present) {
                installGuestArtDexAsset(vm.id)
                val stagedPaint = stagePaintApkToGuestTmp(vm.id)
                val probeRes = if (stagedPaint) {
                    execShell(vm, "art-run --paint-probe /tmp/paradox_paint_app.apk")
                } else {
                    VmShellEntry(0L, "", "Failed to stage assets/paradox_paint_app.apk", -1, 0L)
                }
                val ok = probeRes.exitCode == 0 &&
                    probeRes.output.contains("M6_EXT_GUI_OK") &&
                    probeRes.output.contains("EXT_APK_GUI_OK") &&
                    probeRes.output.contains("key_ring=OK")
                steps += VmSelfTestStep(
                    index = 13,
                    title = "External Graphical APK (PathClassLoader) + Keyboard Bridge",
                    passed = ok,
                    detail = if (ok) {
                        "com.paradox.paint rendered via PathClassLoader + SEV_KEY_CHAR=7 verified"
                    } else {
                        "rc=${probeRes.exitCode}: ${probeRes.output.lineSequence().take(2).joinToString(" | ")}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val stagedPaint = stagePaintApkToGuestTmp(vm.id)
                steps += VmSelfTestStep(
                    index = 13,
                    title = "External Graphical APK (PathClassLoader) + Keyboard Bridge",
                    passed = stagedPaint,
                    detail = "paradox_paint_app.apk staged=$stagedPaint (dalvikvm64 not on host)",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 14 (NEW Milestone 6): Graphical Terminal (/bin/sh) + Guest Networking (DNS + Loopback TCP)
        run {
            val t0 = System.currentTimeMillis()
            val sock = vbinderSocketPath(vm.id)
            if (!vm.rootfsReady || !File(sock).exists() || !systemServerBin.isFile) {
                steps += VmSelfTestStep(
                    index = 14,
                    title = "Graphical Terminal (/bin/sh) + Guest Networking (DNS & TCP)",
                    passed = false,
                    detail = "Install rootfs and boot VM first",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val netSvc = runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--net-info",
                    ),
                    timeoutSec = 8,
                )
                val svcOk = netSvc.exitCode == 0 && netSvc.stdout.contains("NET_STATUS:")
                if (hostCaps.dalvikvm64Present) {
                    installGuestArtDexAsset(vm.id)
                    val netRes = execShell(vm, "art-run --net-probe")
                    val probeOk = netRes.exitCode == 0 &&
                        netRes.output.contains("M6_NET_TERM_OK") &&
                        netRes.output.contains("term_uid0=OK") &&
                        netRes.output.contains("dns_hosts=OK") &&
                        netRes.output.contains("tcp_loopback=OK:")
                    val ok = svcOk && probeOk
                    steps += VmSelfTestStep(
                        index = 14,
                        title = "Graphical Terminal (/bin/sh) + Guest Networking (DNS & TCP)",
                        passed = ok,
                        detail = if (ok) {
                            "${netSvc.stdout.trim()} • ${netRes.output.lineSequence().firstOrNull { it.contains("M6_NET_TERM_OK") }?.trim().orEmpty()}"
                        } else {
                            "svcOk=$svcOk • probeOk=$probeOk (rc=${netRes.exitCode}): ${netRes.output.lineSequence().take(2).joinToString(" | ")}"
                        },
                        durationMs = System.currentTimeMillis() - t0,
                    )
                } else {
                    steps += VmSelfTestStep(
                        index = 14,
                        title = "Graphical Terminal (/bin/sh) + Guest Networking (DNS & TCP)",
                        passed = svcOk,
                        detail = if (svcOk) netSvc.stdout.trim() else "net_rc=${netSvc.exitCode}",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
            }
        }

        // Layer 15 (NEW Milestone 7): Real Standard android.app.Activity APK Runner + View Click + SharedPreferences
        run {
            val t0 = System.currentTimeMillis()
            if (!vm.rootfsReady) {
                steps += VmSelfTestStep(
                    index = 15,
                    title = "Standard android.app.Activity Runner + SharedPreferences",
                    passed = false,
                    detail = "Install rootfs and boot VM first",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else if (hostCaps.dalvikvm64Present) {
                installGuestArtDexAsset(vm.id)
                val stagedDemo = stageDemoApkToGuestTmp(vm.id)
                val actRes = if (stagedDemo) {
                    execShell(vm, "art-run --activity-probe /tmp/paradox_android_demo.apk")
                } else {
                    VmShellEntry(0L, "", "Failed to stage assets/paradox_android_demo.apk", -1, 0L)
                }
                val ok = actRes.exitCode == 0 &&
                    actRes.output.contains("M7_ACTIVITY_OK") &&
                    actRes.output.contains("activity=true") &&
                    actRes.output.contains("clicked=true") &&
                    actRes.output.contains("prefs=OK")
                steps += VmSelfTestStep(
                    index = 15,
                    title = "Standard android.app.Activity Runner + SharedPreferences",
                    passed = ok,
                    detail = if (ok) {
                        actRes.output.lineSequence().firstOrNull { it.contains("M7_ACTIVITY_OK") }?.trim()
                            ?: "HelloAndroidActivity onCreate + click + SharedPreferences verified"
                    } else {
                        "rc=${actRes.exitCode}: ${actRes.output.lineSequence().take(3).joinToString(" | ")}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                val stagedDemo = stageDemoApkToGuestTmp(vm.id)
                steps += VmSelfTestStep(
                    index = 15,
                    title = "Standard android.app.Activity Runner + SharedPreferences",
                    passed = stagedDemo,
                    detail = "paradox_android_demo.apk staged=$stagedDemo (dalvikvm64 not on host)",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }

        // Layer 16 (NEW Milestone 8): Full-Screen Android Virtual Space Hook Readiness
        run {
            val t0 = System.currentTimeMillis()
            val probe = VirtualSpaceRuntime.probeReadiness()
            steps += VmSelfTestStep(
                index = 16,
                title = "Full-Screen Virtual Space Runtime (HiddenApi + ATMS + LoadedApk)",
                passed = probe.ok,
                detail = probe.summary,
                durationMs = System.currentTimeMillis() - t0,
            )
        }

        VmSelfTestReport(
            timestampMs = System.currentTimeMillis(),
            steps = steps,
        )
    }

    // =========================================================================
    // Milestone 4/5/6: Guest APK Package Sandbox & Multi-App ART DEX Runner
    // =========================================================================

    fun builtInGuestApps(): List<GuestAppEntry> = listOf(
        GuestAppEntry(
            packageName = "com.paradox.guest.calc",
            label = "Paradox Calculator",
            subtitle = "Interactive GUI + CLI scientific evaluator inside dalvikvm64",
            isBuiltIn = true,
            versionName = "6.0",
            dexCount = 1,
            artAppKey = "calc",
        ),
        GuestAppEntry(
            packageName = "com.paradox.guest.term",
            label = "Guest Terminal",
            subtitle = "Interactive GUI /bin/sh shell with live host keyboard & quick commands",
            isBuiltIn = true,
            versionName = "6.0",
            dexCount = 1,
            artAppKey = "term",
        ),
        GuestAppEntry(
            packageName = "com.paradox.guest.bench",
            label = "ART CPU & Crypto Bench",
            subtitle = "Interactive GUI + CLI 50k primes + SHA-256 + 4K sort in ART",
            isBuiltIn = true,
            versionName = "6.0",
            dexCount = 1,
            artAppKey = "bench",
        ),
        GuestAppEntry(
            packageName = "com.paradox.guest.sysinfo",
            label = "Guest Device Inspector",
            subtitle = "Interactive GUI + CLI inspector for uid=0, net, /mnt/shared & ART heap",
            isBuiltIn = true,
            versionName = "6.0",
            dexCount = 1,
            artAppKey = "sysinfo",
        ),
        GuestAppEntry(
            packageName = "com.paradox.guest.notes",
            label = "Sandbox Notes",
            subtitle = "Interactive GUI + CLI notes with live keyboard typing & clipboard paste",
            isBuiltIn = true,
            versionName = "6.0",
            dexCount = 1,
            artAppKey = "notes",
        ),
    )

    suspend fun listGuestApps(vmId: String): List<GuestAppEntry> = withContext(Dispatchers.IO) {
        val out = ArrayList<GuestAppEntry>(builtInGuestApps())
        val appRoot = File(instanceDir(vmId), "rootfs/data/app")
        if (appRoot.isDirectory) {
            appRoot.listFiles()?.sortedBy { it.name }?.forEach { pkgDir ->
                val baseApk = File(pkgDir, "base.apk")
                if (!pkgDir.isDirectory || !baseApk.isFile) return@forEach
                val metaFile = File(pkgDir, "meta.json")
                val entry = runCatching {
                    if (metaFile.isFile) {
                        val o = JSONObject(metaFile.readText())
                        val abiArr = o.optJSONArray("abis")
                        val abis = List(abiArr?.length() ?: 0) { abiArr!!.optString(it) }.filter { it.isNotBlank() }
                        GuestAppEntry(
                            packageName = o.optString("packageName", pkgDir.name),
                            label = o.optString("label", pkgDir.name.substringAfterLast('.')),
                            subtitle = o.optString("subtitle", "Installed Guest APK"),
                            isBuiltIn = false,
                            versionName = o.optString("versionName", "1.0"),
                            dexCount = o.optInt("dexCount", 1),
                            nativeAbis = abis,
                            apkPathInGuest = "/data/app/${pkgDir.name}/base.apk",
                            mainActivity = o.optString("mainActivity", ""),
                            sizeBytes = baseApk.length(),
                        )
                    } else {
                        val parsed = ApkManifestParser.inspectApk(baseApk, pkgDir.name)
                        GuestAppEntry(
                            packageName = parsed.packageName,
                            label = parsed.packageName.substringAfterLast('.'),
                            subtitle = "Installed Guest APK (${parsed.dexCount} DEX)",
                            isBuiltIn = false,
                            versionName = parsed.versionName,
                            dexCount = parsed.dexCount,
                            nativeAbis = parsed.nativeAbis,
                            apkPathInGuest = "/data/app/${pkgDir.name}/base.apk",
                            mainActivity = parsed.mainActivity,
                            sizeBytes = parsed.sizeBytes,
                        )
                    }
                }.getOrNull()
                if (entry != null) out += entry
            }
        }
        out
    }

    suspend fun installGuestApk(
        vm: VmInstance,
        sourceUri: Uri,
        displayName: String = "guest.apk",
    ): Result<GuestAppEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "guest.apk" }
            val tmpApk = File(instanceDir(vm.id), "run/$safeName")
            tmpApk.parentFile?.mkdirs()
            context.contentResolver.openInputStream(sourceUri)?.use { inp ->
                tmpApk.outputStream().use { out -> inp.copyTo(out) }
            } ?: error("Unable to open selected APK stream")
            try {
                installGuestApkFromFile(
                    vm = vm,
                    sourceFile = tmpApk,
                    displayNameHint = displayName,
                ).getOrThrow()
            } finally {
                tmpApk.delete()
            }
        }
    }

    suspend fun uninstallGuestApk(vm: VmInstance, packageName: String): Boolean = withContext(Dispatchers.IO) {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val pkgDir = File(instanceDir(vm.id), "rootfs/data/app/$safePkg")
        val dataDir = File(instanceDir(vm.id), "rootfs/data/data/$safePkg")
        val baseApk = File(pkgDir, "base.apk")
        if (baseApk.exists()) baseApk.setWritable(true, false)
        pkgDir.deleteRecursively()
        dataDir.deleteRecursively()
        if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
            runNative(
                listOf(
                    vmdBin.absolutePath, "exec-elf-rootless",
                    "--dir", instanceDir(vm.id).absolutePath,
                    "--loader", loaderBin.absolutePath,
                    "--elf", systemServerBin.absolutePath,
                    "--guest-root", "1",
                    "--arg", "--pm-uninstall",
                    "--arg", safePkg,
                ),
                timeoutSec = 8,
            )
        }
        true
    }

    suspend fun launchGuestApp(
        vm: VmInstance,
        app: GuestAppEntry,
        extraArgs: String = "",
    ): GuestAppLaunchResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        installGuestArtDexAsset(vm.id)

        // Notify live guest ActivityManager over /dev/binder if VM is booted
        var amBanner = ""
        if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
            val amRes = runNative(
                listOf(
                    vmdBin.absolutePath, "exec-elf-rootless",
                    "--dir", instanceDir(vm.id).absolutePath,
                    "--loader", loaderBin.absolutePath,
                    "--elf", systemServerBin.absolutePath,
                    "--guest-root", "1",
                    "--arg", "--am-start",
                    "--arg", app.packageName,
                ),
                timeoutSec = 8,
            )
            if (amRes.exitCode == 0 && amRes.stdout.isNotBlank()) {
                amBanner = "[system_server] ${amRes.stdout.trim()}\n"
            }
        }

        val cmd = if (app.isBuiltIn && app.artAppKey.isNotBlank()) {
            val cleanExtra = extraArgs.trim()
            if (cleanExtra.isNotEmpty()) {
                "art-run --app ${app.artAppKey} $cleanExtra"
            } else {
                "art-run --app ${app.artAppKey}"
            }
        } else {
            "art-run --apk ${app.apkPathInGuest} --exec"
        }

        val shellRes = execShell(vm, cmd)
        GuestAppLaunchResult(
            packageName = app.packageName,
            command = cmd,
            exitCode = shellRes.exitCode,
            output = amBanner + shellRes.output,
            durationMs = shellRes.durationMs,
        )
    }

    // =========================================================================
    // Milestone 5: Live ART Graphical Windows, Sample APK, Shared Folder,
    // Bidirectional Clipboard & Rootfs Data Snapshots (.tar.gz)
    // =========================================================================

    private fun stageSampleApkToGuestTmp(vmId: String): Boolean {
        val dst = File(instanceDir(vmId), "rootfs/tmp/paradox_sample_app.apk")
        dst.parentFile?.mkdirs()
        return runCatching {
            if (dst.exists()) {
                dst.setWritable(true, false)
                dst.delete()
            }
            context.assets.open("paradox_sample_app.apk").use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
            dst.setReadable(true, false)
            dst.setWritable(false, false) // Android 14 Safer DCL (0444 read-only)
            dst.isFile && dst.length() > 256
        }.getOrDefault(false)
    }

    suspend fun installSampleGuestApk(vm: VmInstance): Result<GuestAppEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpApk = File(instanceDir(vm.id), "run/sample_install_tmp.apk")
            tmpApk.parentFile?.mkdirs()
            context.assets.open("paradox_sample_app.apk").use { inp ->
                tmpApk.outputStream().use { out -> inp.copyTo(out) }
            }
            val parsed = ApkManifestParser.inspectApk(tmpApk, "paradox_sample_app")
            val safePkg = parsed.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val pkgDir = File(instanceDir(vm.id), "rootfs/data/app/$safePkg")
            val dataDir = File(instanceDir(vm.id), "rootfs/data/data/$safePkg/files")
            pkgDir.mkdirs()
            dataDir.mkdirs()
            val dstApk = File(pkgDir, "base.apk")
            if (dstApk.exists()) {
                dstApk.setWritable(true, false)
                dstApk.delete()
            }
            tmpApk.copyTo(dstApk, overwrite = true)
            tmpApk.delete()
            dstApk.setReadable(true, false)
            dstApk.setWritable(false, false)

            val subtitle = "v${parsed.versionName} • ${parsed.dexCount} DEX • PathClassLoader Executable Sample"
            val metaObj = JSONObject().apply {
                put("packageName", safePkg)
                put("label", "Hello Paradox APK")
                put("subtitle", subtitle)
                put("versionName", parsed.versionName)
                put("versionCode", parsed.versionCode)
                put("minSdk", parsed.minSdk)
                put("targetSdk", parsed.targetSdk)
                put("dexCount", parsed.dexCount)
                put("mainActivity", parsed.mainActivity)
                put("abis", JSONArray(parsed.nativeAbis))
            }
            File(pkgDir, "meta.json").writeText(metaObj.toString(2))

            if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
                runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--pm-install",
                        "--arg", safePkg,
                    ),
                    timeoutSec = 8,
                )
            }
            GuestAppEntry(
                packageName = safePkg,
                label = "Hello Paradox APK",
                subtitle = subtitle,
                isBuiltIn = false,
                versionName = parsed.versionName,
                dexCount = parsed.dexCount,
                nativeAbis = parsed.nativeAbis,
                apkPathInGuest = "/data/app/$safePkg/base.apk",
                mainActivity = parsed.mainActivity,
                sizeBytes = dstApk.length(),
            )
        }
    }

    fun readSurfaceState(vmId: String): SurfaceWindowState {
        val f = surfaceShmFile(vmId)
        if (!f.isFile || f.length() < 112L) return SurfaceWindowState()
        return runCatching {
            val hdr = ByteArray(112)
            RandomAccessFile(f, "r").use { raf -> raf.readFully(hdr) }
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != 0x50585346) return SurfaceWindowState()
            val active = bb.getInt(16) != 0
            val frameSeq = bb.getInt(20).toLong() and 0xFFFFFFFFL
            val ownerPid = bb.getInt(24)
            val launchSeq = bb.getInt(44)
            fun readCString(off: Int, maxLen: Int): String {
                var end = off
                while (end < off + maxLen && hdr[end] != 0.toByte()) end++
                return String(hdr, off, end - off, Charsets.UTF_8)
            }
            SurfaceWindowState(
                active = active,
                frameSeq = frameSeq,
                ownerPid = ownerPid,
                title = readCString(48, 32),
                launchSeq = launchSeq,
                launchReq = readCString(80, 32),
            )
        }.getOrDefault(SurfaceWindowState())
    }

    fun stopGuestGuiApp(vmId: String) {
        val f = surfaceShmFile(vmId)
        if (f.isFile && f.length() >= 112L) {
            runCatching {
                RandomAccessFile(f, "rw").use { raf ->
                    val zero = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
                    val one = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array()
                    raf.seek(40) // shutdown_req = 1
                    raf.write(one)
                    raf.seek(16) // active = 0
                    raf.write(zero)
                }
            }
        }
        activeGuiProcs.remove(vmId)?.let { proc ->
            runCatching { proc.destroyForcibly() }
        }
    }

    private fun stageDemoApkToGuestTmp(vmId: String): Boolean {
        val dst = File(instanceDir(vmId), "rootfs/tmp/paradox_android_demo.apk")
        dst.parentFile?.mkdirs()
        return runCatching {
            if (dst.exists()) {
                dst.setWritable(true, false)
                dst.delete()
            }
            context.assets.open("paradox_android_demo.apk").use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
            dst.setReadable(true, false)
            dst.setWritable(false, false) // Android 14 Safer DCL (0444 read-only)
            dst.isFile && dst.length() > 256
        }.getOrDefault(false)
    }

    suspend fun installDemoAndroidActivityApk(vm: VmInstance): Result<GuestAppEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpApk = File(instanceDir(vm.id), "run/demo_install_tmp.apk")
            tmpApk.parentFile?.mkdirs()
            context.assets.open("paradox_android_demo.apk").use { inp ->
                tmpApk.outputStream().use { out -> inp.copyTo(out) }
            }
            installGuestApkFromFile(vm, tmpApk, "Android Activity Demo").also {
                tmpApk.delete()
            }.getOrThrow()
        }
    }

    @Suppress("DEPRECATION")
    suspend fun listHostInstalledApps(): List<HostInstalledApp> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val seen = LinkedHashSet<String>()
        val result = ArrayList<HostInstalledApp>()
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (!seen.add(pkg)) continue
            val src = ai.sourceDir ?: continue
            val f = File(src)
            if (!f.isFile || !f.canRead()) continue
            val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
                .ifBlank { pkg.substringAfterLast('.') }
            val ver = runCatching { pm.getPackageInfo(pkg, 0).versionName.orEmpty() }.getOrDefault("")
            val splits = ai.splitSourceDirs?.filter { File(it).isFile && File(it).canRead() }.orEmpty()
            val totalBytes = f.length() + splits.sumOf { File(it).length() }
            result += HostInstalledApp(
                packageName = pkg,
                label = label,
                versionName = ver.ifBlank { "1.0" },
                sourceApkPath = src,
                sizeBytes = totalBytes,
                splitApkPaths = splits,
            )
        }
        result.sortBy { it.label.lowercase(Locale.US) }
        result
    }

    @Suppress("DEPRECATION")
    fun loadGuestApkIcon(vmId: String, packageName: String): Bitmap? = runCatching {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val pkgDir = File(instanceDir(vmId), "rootfs/data/app/$safePkg")
        val cachedIcon = File(pkgDir, "icon.png")
        if (cachedIcon.isFile && cachedIcon.length() > 32) {
            BitmapFactory.decodeFile(cachedIcon.absolutePath)?.let { return@runCatching it }
        }
        val apk = File(pkgDir, "base.apk")
        if (!apk.isFile) return null
        val splitPaths = pkgDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
            ?.map { it.absolutePath }
            .orEmpty()
        val pm = context.packageManager
        val pi = pm.getPackageArchiveInfo(apk.absolutePath, 0) ?: return null
        val ai = pi.applicationInfo ?: return null
        ai.sourceDir = apk.absolutePath
        ai.publicSourceDir = apk.absolutePath
        if (splitPaths.isNotEmpty()) {
            ai.splitSourceDirs = splitPaths.toTypedArray()
            ai.splitPublicSourceDirs = splitPaths.toTypedArray()
        }
        val bmp = drawableToBitmap(ai.loadIcon(pm))
        // Opportunistically cache icon.png so future drawer & trampoline splash loads take < 2 ms!
        runCatching {
            cachedIcon.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 95, out) }
            cachedIcon.setReadable(true, false)
        }
        bmp
    }.getOrNull()

    fun loadHostAppIcon(packageName: String): Bitmap? = runCatching {
        drawableToBitmap(context.packageManager.getApplicationIcon(packageName))
    }.getOrNull()

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val w = drawable.intrinsicWidth.coerceIn(48, 192)
        val h = drawable.intrinsicHeight.coerceIn(48, 192)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }

    @Suppress("DEPRECATION")
    suspend fun installGuestApkFromFile(
        vm: VmInstance,
        sourceFile: File,
        friendlyLabel: String = "",
        splitFiles: List<File> = emptyList(),
        displayNameHint: String = sourceFile.name,
    ): Result<GuestAppEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.isFile || sourceFile.length() < 64) {
                error("Selected file is not a valid APK")
            }

            // Milestone 17: Unpack .xapk / .apks / .apkm / split-bundle archives cleanly instead of
            // copying raw bundle containers to base.apk!
            val hostAbi = com.paradox.vm.vspace.VirtualSpaceRuntime.currentProcessAbi()
            val stageParent = File(instanceDir(vm.id), "run")
            stageParent.mkdirs()
            val bundle = ApkBundleExtractor.extractIfBundle(
                archiveFile = sourceFile,
                stagingParentDir = stageParent,
                preferredAbi = hostAbi,
                displayName = displayNameHint,
            )

            try {
                val effectiveBase = bundle.baseApk
                val effectiveSplits = if (bundle.isBundle) {
                    (bundle.splitApks + splitFiles).distinctBy { it.absolutePath }
                } else {
                    splitFiles
                }

                val parsed = ApkManifestParser.inspectApk(
                    effectiveBase,
                    bundle.manifestPackageName.ifBlank { effectiveBase.name.removeSuffix(".apk") },
                )
                if (!parsed.hasManifest) {
                    error("Selected file '${displayNameHint}' does not contain a valid AndroidManifest.xml")
                }
                val safePkg = parsed.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val pkgDir = File(instanceDir(vm.id), "rootfs/data/app/$safePkg")
                val dataDir = File(instanceDir(vm.id), "rootfs/data/data/$safePkg/files")
                val libDir = File(pkgDir, com.paradox.vm.vspace.VirtualSpaceRuntime.currentProcessLibSubdir())
                pkgDir.mkdirs()
                dataDir.mkdirs()
                libDir.mkdirs()

                // Remove stale split APKs & fast-launch caches from prior installs
                pkgDir.listFiles()?.filter {
                    (it.name.startsWith("split_") && it.name.endsWith(".apk")) ||
                        it.name == "sig_cache.v1" || it.name == "splits_index.v1" ||
                        it.name == "abi_scan.v1" || it.name == "actions_index.v1" ||
                        it.name == "icon.png"
                }?.forEach {
                    it.setWritable(true, false)
                    it.delete()
                }

                val dstApk = File(pkgDir, "base.apk")
                if (dstApk.exists()) {
                    dstApk.setWritable(true, false)
                    dstApk.delete()
                }
                effectiveBase.copyTo(dstApk, overwrite = true)
                dstApk.setReadable(true, false)
                dstApk.setWritable(false, false) // Android 14 Safer DCL (0444)

                val copiedApks = mutableListOf(dstApk)
                effectiveSplits.filter { it.isFile && it.canRead() }.forEachIndexed { idx, sp ->
                    val cleanName = sp.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val dstSplit = File(pkgDir, if (cleanName.startsWith("split_")) cleanName else "split_${idx}_$cleanName")
                    if (dstSplit.exists()) {
                        dstSplit.setWritable(true, false)
                        dstSplit.delete()
                    }
                    sp.copyTo(dstSplit, overwrite = true)
                    dstSplit.setReadable(true, false)
                    dstSplit.setWritable(false, false) // Android 14 Safer DCL (0444)
                    copiedApks += dstSplit
                }

                // Install any OBB expansion files from .xapk into VM isolated /sdcard/Android/obb/<pkg>/
                val vmSdcardRoot = File(instanceDir(vm.id), "rootfs/sdcard")
                var installedObbCount = 0
                for (obb in bundle.obbFiles) {
                    val dstObb = File(vmSdcardRoot, obb.relativeInstallPath)
                    dstObb.parentFile?.mkdirs()
                    obb.file.copyTo(dstObb, overwrite = true)
                    dstObb.setReadable(true, false)
                    installedObbCount++
                }

                // Extract native .so libraries matching this VM process's ABI (64-bit arm64-v8a/x86_64 OR 32-bit armeabi-v7a)
                val want64 = hostAbi.contains("64")
                val abiPrefixes = if (want64) {
                    listOf("lib/$hostAbi/", "lib/arm64-v8a/", "lib/x86_64/")
                } else {
                    listOf("lib/$hostAbi/", "lib/armeabi-v7a/", "lib/armeabi/", "lib/x86/")
                }
                val foundAbis = linkedSetOf<String>()
                foundAbis.addAll(parsed.nativeAbis)
                var totalDexCount = parsed.dexCount
                for (apk in copiedApks) {
                    runCatching {
                        ZipFile(apk).use { zf ->
                            val en = zf.entries()
                            while (en.hasMoreElements()) {
                                val ze = en.nextElement()
                                if (apk != dstApk && ze.name.endsWith(".dex") && !ze.name.contains('/')) {
                                    totalDexCount++
                                }
                                if (!ze.name.startsWith("lib/") || !ze.name.endsWith(".so")) continue
                                val parts = ze.name.split('/')
                                if (parts.size >= 3) foundAbis += parts[1]
                                val matchesPrimary = ze.name.startsWith("lib/$hostAbi/")
                                val matchesFallback = when {
                                    hostAbi.startsWith("arm64") -> ze.name.startsWith("lib/arm64-v8a/")
                                    hostAbi == "armeabi-v7a" -> ze.name.startsWith("lib/armeabi/")
                                    else -> false
                                }
                                if (matchesPrimary || matchesFallback || (abiPrefixes.any { ze.name.startsWith(it) } && libDir.list()?.isEmpty() == true)) {
                                    val soName = ze.name.substringAfterLast('/')
                                    val outSo = File(libDir, soName)
                                    zf.getInputStream(ze).use { inp ->
                                        outSo.outputStream().use { out -> inp.copyTo(out) }
                                    }
                                    outSo.setReadable(true, false)
                                    outSo.setExecutable(true, false)
                                }
                            }
                        }
                    }
                }

                // Fallback: if host app already unpacked matching-bitness ELF .so libs into nativeLibraryDir, copy them too
                if (libDir.listFiles()?.none { it.name.endsWith(".so") } == true) {
                    runCatching {
                        val hostAi = context.packageManager.getApplicationInfo(safePkg, 0)
                        val hostLibDir = hostAi.nativeLibraryDir?.let { File(it) }
                        val wantElfClass = if (want64) 2.toByte() else 1.toByte()
                        hostLibDir?.listFiles()?.filter { it.isFile && it.name.endsWith(".so") && it.canRead() }?.forEach { srcSo ->
                            val header = ByteArray(5)
                            val elfMatches = runCatching {
                                srcSo.inputStream().use { inp -> inp.read(header) == 5 } &&
                                    header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                                    header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte() &&
                                    header[4] == wantElfClass
                            }.getOrDefault(false)
                            if (elfMatches) {
                                val outSo = File(libDir, srcSo.name)
                                srcSo.copyTo(outSo, overwrite = true)
                                outSo.setReadable(true, false)
                                outSo.setExecutable(true, false)
                                foundAbis += hostAbi
                            }
                        }
                    }
                }

                // Pre-warm M11 fast-launch caches (v2/v3 signing certs + DEX/lib/res split index) at install time
                runCatching {
                    com.paradox.vm.vspace.ApkFastCache.readOrBuildSigCache(pkgDir, dstApk)
                    com.paradox.vm.vspace.ApkFastCache.readOrBuildSplitIndex(pkgDir, copiedApks.drop(1), hostAbi)
                }

                // Resolve authentic launcher Activity across base + DEX splits + host PackageManager
                // (prevents Chrome / Play Feature Delivery apps from picking PlayCoreDialogWrapperActivity!)
                val resolvedMainActivity = resolveInstallLauncherActivity(
                    pkg = safePkg,
                    baseMain = parsed.mainActivity,
                    splitApks = copiedApks.drop(1),
                )

                val pm = context.packageManager
                val splitPathArray = copiedApks.drop(1).map { it.absolutePath }.toTypedArray()

                // Cache crisp icon.png right next to base.apk for instant drawer & trampoline splash rendering
                runCatching {
                    val dstIcon = File(pkgDir, "icon.png")
                    var saved = false
                    val pi = pm.getPackageArchiveInfo(dstApk.absolutePath, 0)
                    val ai = pi?.applicationInfo
                    if (ai != null) {
                        ai.sourceDir = dstApk.absolutePath
                        ai.publicSourceDir = dstApk.absolutePath
                        if (splitPathArray.isNotEmpty()) {
                            ai.splitSourceDirs = splitPathArray
                            ai.splitPublicSourceDirs = splitPathArray
                        }
                        val bmp = runCatching { drawableToBitmap(ai.loadIcon(pm)) }.getOrNull()
                        if (bmp != null) {
                            dstIcon.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 95, out) }
                            dstIcon.setReadable(true, false)
                            saved = true
                        }
                    }
                    if (!saved && bundle.bundledIconFile != null && bundle.bundledIconFile.isFile) {
                        bundle.bundledIconFile.copyTo(dstIcon, overwrite = true)
                        dstIcon.setReadable(true, false)
                        saved = true
                    }
                    if (!saved) {
                        val hostIcon = runCatching { loadHostAppIcon(safePkg) }.getOrNull()
                        if (hostIcon != null) {
                            dstIcon.outputStream().use { out -> hostIcon.compress(Bitmap.CompressFormat.PNG, 95, out) }
                            dstIcon.setReadable(true, false)
                        }
                    }
                }

                val resolvedLabel = friendlyLabel.ifBlank {
                    bundle.manifestLabel
                }.ifBlank {
                    runCatching {
                        val pi = pm.getPackageArchiveInfo(dstApk.absolutePath, 0)
                        val ai = pi?.applicationInfo
                        if (ai != null) {
                            ai.sourceDir = dstApk.absolutePath
                            ai.publicSourceDir = dstApk.absolutePath
                            if (splitPathArray.isNotEmpty()) {
                                ai.splitSourceDirs = splitPathArray
                                ai.splitPublicSourceDirs = splitPathArray
                            }
                            ai.loadLabel(pm).toString().trim()
                        } else ""
                    }.getOrDefault("")
                }.ifBlank {
                    safePkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
                }

                val splitTag = if (copiedApks.size > 1) " • ${copiedApks.size - 1} splits" else ""
                val obbTag = if (installedObbCount > 0) " • $installedObbCount OBB" else ""
                val abiTag = if (foundAbis.isEmpty()) "DEX-only" else foundAbis.joinToString("/")
                val subtitle = "v${parsed.versionName} • $totalDexCount DEX$splitTag$obbTag • $abiTag • SDK ${parsed.minSdk}-${parsed.targetSdk}"
                val metaObj = JSONObject().apply {
                    put("packageName", safePkg)
                    put("label", resolvedLabel)
                    put("subtitle", subtitle)
                    put("versionName", parsed.versionName)
                    put("versionCode", parsed.versionCode)
                    put("minSdk", parsed.minSdk)
                    put("targetSdk", parsed.targetSdk)
                    put("dexCount", totalDexCount)
                    put("mainActivity", resolvedMainActivity)
                    put("abis", JSONArray(foundAbis.toList()))
                }
                File(pkgDir, "meta.json").writeText(metaObj.toString(2))

                if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
                    runNative(
                        listOf(
                            vmdBin.absolutePath, "exec-elf-rootless",
                            "--dir", instanceDir(vm.id).absolutePath,
                            "--loader", loaderBin.absolutePath,
                            "--elf", systemServerBin.absolutePath,
                            "--guest-root", "1",
                            "--arg", "--pm-install",
                            "--arg", safePkg,
                        ),
                        timeoutSec = 8,
                    )
                }
                val totalApkBytes = copiedApks.sumOf { it.length() }
                GuestAppEntry(
                    packageName = safePkg,
                    label = resolvedLabel,
                    subtitle = subtitle,
                    isBuiltIn = false,
                    versionName = parsed.versionName,
                    dexCount = totalDexCount,
                    nativeAbis = foundAbis.toList(),
                    apkPathInGuest = "/data/app/$safePkg/base.apk",
                    mainActivity = resolvedMainActivity,
                    sizeBytes = totalApkBytes,
                )
            } finally {
                bundle.cleanup()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveInstallLauncherActivity(
        pkg: String,
        baseMain: String,
        splitApks: List<File>,
    ): String {
        if (baseMain.isNotBlank() && !VirtualSpaceRuntime.isBogusLauncherActivity(baseMain)) {
            return baseMain
        }
        // Check split APKs (e.g. Chrome's split_chrome.apk declares the real MAIN+LAUNCHER activity-alias!)
        for (sp in splitApks) {
            val spMain = runCatching { ApkManifestParser.inspectApk(sp, pkg).mainActivity }.getOrDefault("")
            if (spMain.isNotBlank() && !VirtualSpaceRuntime.isBogusLauncherActivity(spMain)) {
                return spMain
            }
        }
        // Check host PackageManager launch intent when the app is also installed on the host phone
        runCatching {
            val pm = context.packageManager
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            val comp = launchIntent?.component
            if (comp != null) {
                val ai = runCatching { pm.getActivityInfo(comp, 0) }.getOrNull()
                val target = ai?.targetActivity?.takeIf { it.isNotBlank() } ?: comp.className
                if (target.isNotBlank() && !VirtualSpaceRuntime.isBogusLauncherActivity(target)) {
                    return if (target.startsWith('.')) pkg + target else target
                }
            }
        }
        return baseMain
    }

    private fun stagePaintApkToGuestTmp(vmId: String): Boolean {
        val dst = File(instanceDir(vmId), "rootfs/tmp/paradox_paint_app.apk")
        dst.parentFile?.mkdirs()
        return runCatching {
            if (dst.exists()) {
                dst.setWritable(true, false)
                dst.delete()
            }
            context.assets.open("paradox_paint_app.apk").use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
            dst.setReadable(true, false)
            dst.setWritable(false, false) // Android 14 Safer DCL (0444 read-only)
            dst.isFile && dst.length() > 256
        }.getOrDefault(false)
    }

    suspend fun installPaintGuestApk(vm: VmInstance): Result<GuestAppEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpApk = File(instanceDir(vm.id), "run/paint_install_tmp.apk")
            tmpApk.parentFile?.mkdirs()
            context.assets.open("paradox_paint_app.apk").use { inp ->
                tmpApk.outputStream().use { out -> inp.copyTo(out) }
            }
            val parsed = ApkManifestParser.inspectApk(tmpApk, "paradox_paint_app")
            val safePkg = parsed.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val pkgDir = File(instanceDir(vm.id), "rootfs/data/app/$safePkg")
            val dataDir = File(instanceDir(vm.id), "rootfs/data/data/$safePkg/files")
            pkgDir.mkdirs()
            dataDir.mkdirs()
            val dstApk = File(pkgDir, "base.apk")
            if (dstApk.exists()) {
                dstApk.setWritable(true, false)
                dstApk.delete()
            }
            tmpApk.copyTo(dstApk, overwrite = true)
            tmpApk.delete()
            dstApk.setReadable(true, false)
            dstApk.setWritable(false, false)

            val subtitle = "v${parsed.versionName} • ${parsed.dexCount} DEX • Interactive Touch Paint + Physics GUI APK"
            val metaObj = JSONObject().apply {
                put("packageName", safePkg)
                put("label", "Paradox Paint APK")
                put("subtitle", subtitle)
                put("versionName", parsed.versionName)
                put("versionCode", parsed.versionCode)
                put("minSdk", parsed.minSdk)
                put("targetSdk", parsed.targetSdk)
                put("dexCount", parsed.dexCount)
                put("mainActivity", parsed.mainActivity)
                put("abis", JSONArray(parsed.nativeAbis))
            }
            File(pkgDir, "meta.json").writeText(metaObj.toString(2))

            if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
                runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--pm-install",
                        "--arg", safePkg,
                    ),
                    timeoutSec = 8,
                )
            }
            GuestAppEntry(
                packageName = safePkg,
                label = "Paradox Paint APK",
                subtitle = subtitle,
                isBuiltIn = false,
                versionName = parsed.versionName,
                dexCount = parsed.dexCount,
                nativeAbis = parsed.nativeAbis,
                apkPathInGuest = "/data/app/$safePkg/base.apk",
                mainActivity = parsed.mainActivity,
                sizeBytes = dstApk.length(),
            )
        }
    }

    fun launchApkInVirtualSpace(vm: VmInstance, app: GuestAppEntry): Result<String> =
        VirtualSpaceLauncher.launchApkFullScreen(context, instanceDir(vm.id), vm.id, app)

    fun installApkViaAndroidSystem(vm: VmInstance, app: GuestAppEntry): Result<Unit> {
        val safePkg = app.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val baseApk = File(instanceDir(vm.id), "rootfs/data/app/$safePkg/base.apk")
        return VirtualSpaceLauncher.installViaAndroidSystem(context, baseApk)
    }

    suspend fun launchGuestGuiApk(vm: VmInstance, app: GuestAppEntry): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apkGuestPath = app.apkPathInGuest.ifBlank { error("Missing guest APK path") }
            stopGuestGuiApp(vm.id)
            installGuestArtDexAsset(vm.id)

            if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
                runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--wm-open",
                        "--arg", app.packageName,
                    ),
                    timeoutSec = 6,
                )
            }

            val pb = ProcessBuilder(
                vmdBin.absolutePath, "exec-rootless",
                "--dir", instanceDir(vm.id).absolutePath,
                "--loader", loaderBin.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
                "--guest-root", if (vm.guestRootEnabled) "1" else "0",
                "--cmd", "art-run --gui apk $apkGuestPath",
            )
            pb.environment()["LD_LIBRARY_PATH"] = nativeDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            activeGuiProcs[vm.id] = proc
            Thread {
                runCatching { proc.inputStream.bufferedReader().use { it.readText() } }
                activeGuiProcs.remove(vm.id, proc)
            }.apply { isDaemon = true; start() }
            "Launched external GUI APK: ${app.packageName}"
        }
    }

    fun sendGuestText(vmId: String, text: String, pressEnter: Boolean = false): Boolean {
        return VmFramebufferBridge.sendText(inputSocketPath(vmId), text, pressEnter)
    }

    fun sendGuestChar(vmId: String, code: Int): Boolean {
        return VmFramebufferBridge.sendChar(inputSocketPath(vmId), code)
    }

    suspend fun launchGuestGuiApp(vm: VmInstance, appKey: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val norm = appKey.lowercase(Locale.US).trim()
            if (norm == "demo" || norm == "com.paradox.demo") {
                val baseApk = File(instanceDir(vm.id), "rootfs/data/app/com.paradox.demo/base.apk")
                if (!baseApk.isFile) {
                    installDemoAndroidActivityApk(vm).getOrThrow()
                }
                val demoEntry = GuestAppEntry(
                    packageName = "com.paradox.demo",
                    label = "Android Activity Demo",
                    subtitle = "Standard android.app.Activity APK",
                    isBuiltIn = false,
                    versionName = "7.0",
                    apkPathInGuest = "/data/app/com.paradox.demo/base.apk",
                )
                return@runCatching launchGuestGuiApk(vm, demoEntry).getOrThrow()
            }
            if (norm == "paint" || norm == "com.paradox.paint") {
                val baseApk = File(instanceDir(vm.id), "rootfs/data/app/com.paradox.paint/base.apk")
                if (!baseApk.isFile) {
                    installPaintGuestApk(vm).getOrThrow()
                }
                val paintEntry = GuestAppEntry(
                    packageName = "com.paradox.paint",
                    label = "Paradox Paint APK",
                    subtitle = "External Interactive GUI APK",
                    isBuiltIn = false,
                    versionName = "6.0",
                    apkPathInGuest = "/data/app/com.paradox.paint/base.apk",
                )
                return@runCatching launchGuestGuiApk(vm, paintEntry).getOrThrow()
            }
            val cleanKey = when (norm) {
                "calc", "com.paradox.guest.calc" -> "calc"
                "term", "com.paradox.guest.term" -> "term"
                "bench", "com.paradox.guest.bench" -> "bench"
                "sysinfo", "com.paradox.guest.sysinfo" -> "sysinfo"
                "notes", "com.paradox.guest.notes" -> "notes"
                else -> error("Unsupported GUI app: $appKey")
            }
            stopGuestGuiApp(vm.id)
            installGuestArtDexAsset(vm.id)

            // Register window in live guest system_server WindowManager over /dev/binder
            if (File(vbinderSocketPath(vm.id)).exists() && systemServerBin.isFile) {
                runNative(
                    listOf(
                        vmdBin.absolutePath, "exec-elf-rootless",
                        "--dir", instanceDir(vm.id).absolutePath,
                        "--loader", loaderBin.absolutePath,
                        "--elf", systemServerBin.absolutePath,
                        "--guest-root", "1",
                        "--arg", "--wm-open",
                        "--arg", "com.paradox.guest.$cleanKey",
                    ),
                    timeoutSec = 6,
                )
            }

            val pb = ProcessBuilder(
                vmdBin.absolutePath, "exec-rootless",
                "--dir", instanceDir(vm.id).absolutePath,
                "--loader", loaderBin.absolutePath,
                "--servicemgr", servicemgrBin.absolutePath,
                "--system-server", systemServerBin.absolutePath,
                "--guest-root", if (vm.guestRootEnabled) "1" else "0",
                "--cmd", "art-run --gui $cleanKey",
            )
            pb.environment()["LD_LIBRARY_PATH"] = nativeDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            activeGuiProcs[vm.id] = proc
            Thread {
                runCatching { proc.inputStream.bufferedReader().use { it.readText() } }
                activeGuiProcs.remove(vm.id, proc)
            }.apply { isDaemon = true; start() }
            "Launched ART GUI window: $cleanKey"
        }
    }

    // ---- Host <-> Guest Shared Folder Bridge (/mnt/shared) ----

    fun listSharedFiles(vmId: String): List<SharedFileItem> {
        val dir = sharedDir(vmId)
        return dir.listFiles()
            ?.filter { !it.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { SharedFileItem(it.name, if (it.isFile) it.length() else 0L, it.isDirectory) }
            .orEmpty()
    }

    suspend fun importFileToShared(vmId: String, uri: Uri, displayName: String): Result<SharedFileItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val safeName = displayName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "shared_file.bin" }
                val dst = File(sharedDir(vmId), safeName)
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    dst.outputStream().use { out -> inp.copyTo(out) }
                } ?: error("Cannot open selected file")
                dst.setReadable(true, false)
                SharedFileItem(dst.name, dst.length(), false)
            }
        }

    fun createSampleSharedFile(vmId: String): SharedFileItem {
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val f = File(sharedDir(vmId), "host_note_$stamp.txt")
        f.writeText("Hello from Android Host to Paradox VM Guest!\nMounted live at /mnt/shared/${f.name}\n")
        f.setReadable(true, false)
        return SharedFileItem(f.name, f.length(), false)
    }

    fun deleteSharedFile(vmId: String, name: String): Boolean {
        val f = File(sharedDir(vmId), name)
        return f.exists() && f.deleteRecursively()
    }

    // ---- Host <-> Guest Bidirectional Clipboard Bridge (/dev/paradox_clipboard) ----

    fun pushHostClipboardToGuest(vmId: String, text: String): Boolean = runCatching {
        val f = clipboardFile(vmId)
        f.parentFile?.mkdirs()
        f.writeText(text.take(65536))
        true
    }.getOrDefault(false)

    fun readGuestClipboard(vmId: String): String = runCatching {
        val f = clipboardFile(vmId)
        if (f.isFile) f.readText().take(65536) else ""
    }.getOrDefault("")

    // ---- VM /data Partition Snapshots (.tar.gz backup & restore — preserves base rootfs OS) ----

    fun listSnapshots(vmId: String): List<VmSnapshotInfo> {
        return snapshotsDir(vmId).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".tar.gz") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { VmSnapshotInfo(it.name, it.length(), it.lastModified()) }
            .orEmpty()
    }

    private fun writeUstarEntry(out: BufferedOutputStream, relPath: String, file: File) {
        val cleanPath = relPath.trimStart('/').take(99)
        if (cleanPath.isEmpty()) return
        val hdr = ByteArray(512)
        val pathBytes = cleanPath.toByteArray(Charsets.UTF_8)
        System.arraycopy(pathBytes, 0, hdr, 0, pathBytes.size.coerceAtMost(99))
        val isDir = file.isDirectory
        val size = if (isDir) 0L else file.length()
        fun putOctal(off: Int, len: Int, value: Long) {
            val s = java.lang.Long.toOctalString(value).padStart(len - 1, '0').takeLast(len - 1)
            val b = s.toByteArray(Charsets.US_ASCII)
            System.arraycopy(b, 0, hdr, off, b.size)
            hdr[off + len - 1] = 0
        }
        putOctal(100, 8, if (isDir) 0x1EDL else 0x1A4L)
        putOctal(108, 8, 0L)
        putOctal(116, 8, 0L)
        putOctal(124, 12, size)
        putOctal(136, 12, file.lastModified() / 1000L)
        for (i in 148 until 156) hdr[i] = ' '.code.toByte()
        hdr[156] = if (isDir) '5'.code.toByte() else '0'.code.toByte()
        val magic = "ustar\u000000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, hdr, 257, magic.size)
        var cksum = 0L
        for (b in hdr) cksum += (b.toInt() and 0xFF)
        putOctal(148, 7, cksum)
        hdr[155] = ' '.code.toByte()

        out.write(hdr)
        if (!isDir && size > 0L) {
            file.inputStream().use { inp ->
                val buf = ByteArray(16384)
                var remaining = size
                while (remaining > 0L) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
            val rem = (size % 512L).toInt()
            if (rem != 0) out.write(ByteArray(512 - rem))
        }
    }

    suspend fun createSnapshot(vm: VmInstance, label: String = ""): Result<VmSnapshotInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val cleanLabel = label.replace(Regex("[^A-Za-z0-9_-]"), "").take(20)
                val name = if (cleanLabel.isNotBlank()) "snap_${cleanLabel}_$stamp.tar.gz" else "snap_$stamp.tar.gz"
                val outFile = File(snapshotsDir(vm.id), name)
                val dataRoot = File(instanceDir(vm.id), "rootfs/data").apply { mkdirs() }

                BufferedOutputStream(GZIPOutputStream(outFile.outputStream())).use { tarOut ->
                    dataRoot.walkTopDown().forEach { f ->
                        val rel = f.relativeTo(dataRoot).path
                        if (rel.isNotEmpty() && rel.length < 98) {
                            writeUstarEntry(tarOut, rel, f)
                        }
                    }
                    tarOut.write(ByteArray(1024)) // TAR EOF blocks
                    tarOut.flush()
                }
                VmSnapshotInfo(outFile.name, outFile.length(), outFile.lastModified())
            }
        }

    suspend fun restoreSnapshot(vm: VmInstance, fileName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val snapFile = File(snapshotsDir(vm.id), fileName)
                if (!snapFile.isFile) error("Snapshot not found: $fileName")
                val dataRoot = File(instanceDir(vm.id), "rootfs/data")
                File(dataRoot, "app").walkTopDown().forEach { f ->
                    if (f.isFile && !f.canWrite()) f.setWritable(true, false)
                }
                VmRomManager.extractTarGzToRootfs(snapFile, dataRoot) { _, _ -> }
                File(dataRoot, "app").walkTopDown().forEach { f ->
                    if (f.isFile && f.name == "base.apk") {
                        f.setReadable(true, false)
                        f.setWritable(false, false)
                    }
                }
            }
        }

    fun deleteSnapshot(vmId: String, fileName: String): Boolean {
        val f = File(snapshotsDir(vmId), fileName)
        return f.isFile && f.delete()
    }
}
