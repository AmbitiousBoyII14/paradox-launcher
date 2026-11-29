/*
 * Copyright (C) 2026 Paradox Launcher Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.lawnchair.paradox.vm.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import app.lawnchair.paradox.vm.bridge.VmPrivilegeBridge
import app.lawnchair.paradox.vm.model.CompanionAppInfo
import app.lawnchair.paradox.vm.model.GuestAppEntry
import app.lawnchair.paradox.vm.model.RomFormat
import app.lawnchair.paradox.vm.model.VmExecResult
import app.lawnchair.paradox.vm.model.VmHostCapabilities
import app.lawnchair.paradox.vm.model.VmInstance
import app.lawnchair.paradox.vm.model.VmRomImage
import app.lawnchair.paradox.vm.model.VmRuntimeMode
import app.lawnchair.paradox.vm.model.VmRuntimeState
import app.lawnchair.paradox.vm.model.VmStatus
import app.lawnchair.paradox.vm.service.ParadoxVmService
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Orchestrates isolated virtual guest instances using two genuine clean-room engines bundled
 * in nativeLibraryDir (Android 10–15 W^X compliant):
 *  1. Native Android Container (`libparadox_vmd.so boot`): requires host root (`uid 0`) + kernel namespaces/loop.
 *  2. Rootless Linux Userspace Runtime (`libparadox_vmd.so boot-rootless` + `libparadox_loader.so`):
 *     runs real Alpine ARM64 rootfs with toggleable virtual guest `uid=0` on unrooted ARM64 devices.
 *
 * Zero background threads run when no VM instance is active.
 */
class ParadoxVmEngine(
    private val context: Context,
    private val privilegeBridge: VmPrivilegeBridge,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val instancesRoot = File(context.filesDir, "paradox_vm/instances").also { it.mkdirs() }

    val instanceStore = VmInstanceStore(File(context.filesDir, "paradox_vm/instances.json"))
    val romManager = VmRomManager(context)

    val instances: StateFlow<List<VmInstance>> = instanceStore.instances

    private val _capabilities = MutableStateFlow(VmHostCapabilities())
    val capabilities: StateFlow<VmHostCapabilities> = _capabilities.asStateFlow()

    private val _runtimeStates = MutableStateFlow<Map<String, VmRuntimeState>>(emptyMap())
    val runtimeStates: StateFlow<Map<String, VmRuntimeState>> = _runtimeStates.asStateFlow()

    private var monitorJob: Job? = null

    val hostAbis: List<String> = Build.SUPPORTED_ABIS.toList()

    fun daemonBinaryPath(): String = File(context.applicationInfo.nativeLibraryDir, "libparadox_vmd.so").absolutePath

    fun loaderBinaryPath(): String = File(context.applicationInfo.nativeLibraryDir, "libparadox_loader.so").absolutePath

    fun isDaemonBinaryPresent(): Boolean = File(daemonBinaryPath()).exists()

    fun isLoaderBinaryPresent(): Boolean = File(loaderBinaryPath()).exists()

    fun detectInstalledCompanions(): List<CompanionAppInfo> {
        val candidates = listOf(
            CompanionAppInfo("VineOS", "com.hexadecinull.vineos"),
            CompanionAppInfo("VineOS (Debug)", "com.hexadecinull.vineos.debug"),
            CompanionAppInfo("Twoyi", "io.twoyi"),
            CompanionAppInfo("Virtual Master", "com.clone.android.dual.space"),
        )
        return candidates.filter { info ->
            runCatching {
                context.packageManager.getPackageInfo(info.packageName, 0)
                true
            }.getOrDefault(false)
        }
    }

    fun detectVineOsCompanionPackage(): String? =
        detectInstalledCompanions()
            .firstOrNull { it.packageName.startsWith("com.hexadecinull.vineos") }
            ?.packageName

    fun launchCompanionApp(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return true
    }

    fun launchVineOsCompanion(): Boolean {
        val pkg = detectVineOsCompanionPackage() ?: return false
        return launchCompanionApp(pkg)
    }

    suspend fun probeHostCapabilities(): VmHostCapabilities = withContext(Dispatchers.IO) {
        val companions = detectInstalledCompanions()
        val vinePkg = companions.firstOrNull { it.packageName.startsWith("com.hexadecinull.vineos") }?.packageName
        val privLabel = privilegeBridge.activePrivilegeLabel()
        val bin = daemonBinaryPath()
        val loaderOk = isLoaderBinaryPresent()

        if (!File(bin).exists()) {
            val missing = VmHostCapabilities(
                probed = false,
                loaderPresent = loaderOk,
                privilegeSource = privLabel,
                vineOsInstalled = vinePkg != null,
                vineOsPackage = vinePkg,
                installedCompanions = companions,
                probeError = "Native binary not extracted at $bin (check APK native libs / ABI).",
            )
            _capabilities.value = missing
            return@withContext missing
        }

        val res = privilegeBridge.executeHostCommand("${shellQuote(bin)} probe", preferGlobalMountNamespace = true)
        var parsed = VmProbeParser.parseHostCapabilities(
            rawOutput = res.stdout,
            privilegeSource = privLabel,
            vineOsPackage = vinePkg,
            loaderPresent = loaderOk,
            installedCompanions = companions,
            error = if (!res.isSuccess) res.stderr.ifBlank { "probe exited with code ${res.exitCode}" } else null,
        )

        // When probed via Shizuku (uid 2000), also test local app process ptrace/execmem so
        // rootless Linux eligibility reflects the app's own sandbox UID accurately.
        if (!parsed.canBootNativeContainer && parsed.uid == 2000) {
            val localRes = executeLocalBinary(listOf(bin, "probe"))
            if (localRes.isSuccess) {
                val localParsed = VmProbeParser.parseHostCapabilities(
                    rawOutput = localRes.stdout,
                    privilegeSource = privLabel,
                    vineOsPackage = vinePkg,
                    loaderPresent = loaderOk,
                    installedCompanions = companions,
                )
                parsed = parsed.copy(
                    ptraceOk = localParsed.ptraceOk,
                    ptraceErrno = localParsed.ptraceErrno,
                    execMemOk = localParsed.execMemOk,
                    execMemErrno = localParsed.execMemErrno,
                    rwxAnonOk = localParsed.rwxAnonOk,
                )
            }
        }

        _capabilities.value = parsed
        parsed
    }

    suspend fun createInstance(
        name: String,
        rom: VmRomImage,
        ramMb: Int,
        cpuCores: Int,
        storageMb: Int,
        displayWidth: Int,
        displayHeight: Int,
        guestRootEnabled: Boolean,
    ): Result<VmInstance> = withContext(Dispatchers.IO) {
        runCatching {
            require(!rom.isUnsupportedProprietary) {
                rom.compatibilityNote.ifBlank {
                    "This proprietary ROM format cannot be booted by Paradox VM."
                }
            }
            val sysPath = rom.localSystemPath
            require(!sysPath.isNullOrBlank() && File(sysPath).exists()) {
                "ROM image is not downloaded or missing on disk."
            }
            val caps = _capabilities.value
            val safeRam = VmResourcePolicy.clampRamMb(ramMb, caps.totalRamMb)
            val safeCores = VmResourcePolicy.clampCpuCores(cpuCores, caps.cpuCores)
            val mode = if (rom.format == RomFormat.LINUX_ROOTFS_TAR_GZ) {
                VmRuntimeMode.ROOTLESS_LINUX
            } else {
                VmRuntimeMode.ANDROID_CONTAINER
            }
            val id = "vm-${UUID.randomUUID().toString().take(8)}"
            val dir = File(instancesRoot, id).also {
                it.mkdirs()
                File(it, "data").mkdirs()
                File(it, "overlay/upper").mkdirs()
                File(it, "overlay/work").mkdirs()
                File(it, "run").mkdirs()
            }

            val instance = VmInstance(
                id = id,
                name = name.trim().ifBlank { rom.displayName },
                romId = rom.id,
                romDisplayName = rom.displayName,
                androidVersion = rom.androidVersion,
                systemImagePath = sysPath,
                vendorImagePath = rom.localVendorPath?.takeIf { File(it).exists() },
                instanceDir = dir.absolutePath,
                runtimeMode = mode,
                ramMb = safeRam,
                cpuCores = safeCores,
                storageMb = storageMb.coerceIn(1024, 65536),
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                guestRootEnabled = guestRootEnabled,
            )
            instanceStore.upsert(instance)
            updateRuntimeState(id) { VmRuntimeState(instanceId = id, status = VmStatus.STOPPED) }
            instance
        }
    }

    suspend fun updateInstanceConfig(
        instanceId: String,
        name: String,
        ramMb: Int,
        cpuCores: Int,
        storageMb: Int,
        displayWidth: Int,
        displayHeight: Int,
        guestRootEnabled: Boolean,
    ): Result<VmInstance> = withContext(Dispatchers.IO) {
        runCatching {
            val existing = instanceStore.getById(instanceId) ?: error("Instance not found")
            val state = _runtimeStates.value[instanceId]
            require(state == null || state.status == VmStatus.STOPPED || state.status == VmStatus.ERROR) {
                "Stop the instance before changing hardware or guest root settings."
            }
            val caps = _capabilities.value
            val updated = existing.copy(
                name = name.trim().ifBlank { existing.name },
                ramMb = VmResourcePolicy.clampRamMb(ramMb, caps.totalRamMb),
                cpuCores = VmResourcePolicy.clampCpuCores(cpuCores, caps.cpuCores),
                storageMb = storageMb.coerceIn(1024, 65536),
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                guestRootEnabled = guestRootEnabled,
            )
            instanceStore.upsert(updated)
            updated
        }
    }

    suspend fun startInstance(instanceId: String): Result<VmRuntimeState> = withContext(Dispatchers.IO) {
        runCatching {
            val instance = instanceStore.getById(instanceId) ?: error("Instance not found")
            val bin = daemonBinaryPath()
            require(File(bin).exists()) { "Native daemon binary missing at $bin" }
            require(File(instance.systemImagePath).exists()) {
                "ROM image missing at ${instance.systemImagePath}"
            }

            val caps = if (_capabilities.value.probed) _capabilities.value else probeHostCapabilities()

            if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                return@runCatching startRootlessInstance(instance, caps, bin)
            }

            // Detect incompatible Virtual Master proprietary images before attempting container mount
            val inspected = RomInspector.inspectFile(
                File(instance.systemImagePath),
                instance.romDisplayName.ifBlank { File(instance.systemImagePath).name },
            )
            if (inspected.format == RomFormat.VIRTUAL_MASTER_PROPRIETARY) {
                val errState = VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.ERROR,
                    lastMessage = inspected.note,
                )
                updateRuntimeState(instanceId) { errState }
                error(inspected.note)
            }

            if (!caps.canBootNativeContainer) {
                val msg = buildString {
                    append(caps.readinessSummary)
                    if (caps.canBootRootlessLinux) {
                        append(" To boot a VM right now without root, download 'Alpine Linux 3.21 ARM64 (Rootless)' in the ROM Images tab and create a new instance.")
                    }
                }
                val errState = VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.ERROR,
                    lastMessage = msg,
                )
                updateRuntimeState(instanceId) { errState }
                error(msg)
            }

            updateRuntimeState(instanceId) {
                VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.BOOTING,
                    lastMessage = "Mounting Android guest image and allocating BinderFS…",
                )
            }

            startVmForegroundService()

            val cmd = buildString {
                append(shellQuote(bin))
                append(" boot")
                append(" --id ").append(shellQuote(instance.id))
                append(" --dir ").append(shellQuote(instance.instanceDir))
                append(" --system ").append(shellQuote(instance.systemImagePath))
                if (!instance.vendorImagePath.isNullOrBlank() && File(instance.vendorImagePath).exists()) {
                    append(" --vendor ").append(shellQuote(instance.vendorImagePath))
                }
                append(" --ram ").append(instance.ramMb)
                append(" --cpu ").append(instance.cpuCores)
                append(" --storage ").append(instance.storageMb)
                append(" --width ").append(instance.displayWidth)
                append(" --height ").append(instance.displayHeight)
                append(" --guest-root ").append(if (instance.guestRootEnabled) "1" else "0")
            }

            val res = privilegeBridge.executeHostCommand(cmd, preferGlobalMountNamespace = true)
            val kv = VmProbeParser.parseKeyValues(res.stdout)
            val pid = kv["pid"]?.toIntOrNull() ?: -1
            val bootLog = readBootLogTail(instance.instanceDir)

            if (!res.isSuccess || kv["booted"] != "1" || pid <= 0) {
                val errMsg = res.stderr.ifBlank { res.stdout.ifBlank { "Guest init exited (code ${res.exitCode})" } }
                val errState = VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.ERROR,
                    initPid = -1,
                    lastMessage = errMsg,
                    bootLogTail = bootLog,
                )
                updateRuntimeState(instanceId) { errState }
                stopVmServiceIfIdle()
                error(errMsg)
            }

            instanceStore.upsert(instance.copy(lastUsedAt = System.currentTimeMillis()))
            val runningState = VmRuntimeState(
                instanceId = instanceId,
                status = VmStatus.RUNNING,
                initPid = pid,
                lastMessage = "Guest init running (host PID $pid, BinderFS=${kv["binderfs_nodes"] ?: "0"}, cgroups=${kv["cgroups_applied"] ?: "0"})",
                bootLogTail = bootLog,
            )
            updateRuntimeState(instanceId) { runningState }
            ensureMonitorRunning()
            runningState
        }
    }

    private suspend fun startRootlessInstance(
        instance: VmInstance,
        caps: VmHostCapabilities,
        daemonBin: String,
    ): VmRuntimeState {
        val loaderBin = loaderBinaryPath()
        if (!caps.canBootRootlessLinux || !File(loaderBin).exists()) {
            val msg = "Rootless runtime unavailable on this device (arch=${caps.arch}, ptrace=${caps.ptraceOk} e=${caps.ptraceErrno}, execmem=${caps.execMemOk} e=${caps.execMemErrno}, loader=${File(loaderBin).exists()})."
            val errState = VmRuntimeState(
                instanceId = instance.id,
                status = VmStatus.ERROR,
                lastMessage = msg,
            )
            updateRuntimeState(instance.id) { errState }
            error(msg)
        }

        val rootfsDir = File(instance.instanceDir, "rootfs")
        val marker = File(rootfsDir, ".paradox_extracted")
        if (!marker.exists()) {
            updateRuntimeState(instance.id) {
                VmRuntimeState(
                    instanceId = instance.id,
                    status = VmStatus.BOOTING,
                    lastMessage = "Extracting rootless Linux rootfs into isolated workspace…",
                )
            }
            RootfsTarExtractor.extractTarGz(
                tarGzFile = File(instance.systemImagePath),
                destDir = rootfsDir,
                hostname = instance.id,
            )
        }

        updateRuntimeState(instance.id) {
            VmRuntimeState(
                instanceId = instance.id,
                status = VmStatus.BOOTING,
                lastMessage = "Booting rootless guest via ptrace + W^X ELF64 loader…",
            )
        }

        startVmForegroundService()

        val res = executeLocalBinary(
            listOf(
                daemonBin,
                "boot-rootless",
                "--id",
                instance.id,
                "--dir",
                instance.instanceDir,
                "--loader",
                loaderBin,
                "--guest-root",
                if (instance.guestRootEnabled) "1" else "0",
            ),
        )
        val kv = VmProbeParser.parseKeyValues(res.stdout)
        val pid = kv["pid"]?.toIntOrNull() ?: -1
        val bootLog = readBootLogTail(instance.instanceDir)

        if (!res.isSuccess || kv["booted"] != "1" || pid <= 0) {
            val errMsg = res.stderr.ifBlank { res.stdout.ifBlank { "Rootless guest exited (code ${res.exitCode})" } }
            val errState = VmRuntimeState(
                instanceId = instance.id,
                status = VmStatus.ERROR,
                initPid = -1,
                lastMessage = errMsg,
                bootLogTail = bootLog,
            )
            updateRuntimeState(instance.id) { errState }
            stopVmServiceIfIdle()
            error(errMsg)
        }

        val guestOs = kv["guest_os"].orEmpty().ifBlank { "Alpine Linux" }
        instanceStore.upsert(instance.copy(lastUsedAt = System.currentTimeMillis()))
        val runningState = VmRuntimeState(
            instanceId = instance.id,
            status = VmStatus.RUNNING,
            initPid = pid,
            guestBootCompleted = true,
            lastMessage = "$guestOs booted rootlessly (PID $pid, Guest Root=${if (instance.guestRootEnabled) "uid 0" else "uid ${caps.uid}"})",
            bootLogTail = bootLog,
        )
        updateRuntimeState(instance.id) { runningState }
        ensureMonitorRunning()
        return runningState
    }

    suspend fun stopInstance(instanceId: String, forceKill: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val instance = instanceStore.getById(instanceId) ?: error("Instance not found")
            val bin = daemonBinaryPath()
            if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                val args = mutableListOf(bin, "stop", "--dir", instance.instanceDir)
                if (forceKill) args += "--force"
                executeLocalBinary(args)
            } else {
                val forceFlag = if (forceKill) " --force" else ""
                privilegeBridge.executeHostCommand(
                    "${shellQuote(bin)} stop --dir ${shellQuote(instance.instanceDir)}$forceFlag",
                    preferGlobalMountNamespace = true,
                )
            }
            updateRuntimeState(instanceId) {
                VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.STOPPED,
                    lastMessage = if (forceKill) "Force-stopped" else "Stopped cleanly",
                    bootLogTail = readBootLogTail(instance.instanceDir),
                )
            }
            stopVmServiceIfIdle()
        }
    }

    suspend fun resetInstance(instanceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val instance = instanceStore.getById(instanceId) ?: error("Instance not found")
            val bin = daemonBinaryPath()
            val res = if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                executeLocalBinary(listOf(bin, "reset", "--dir", instance.instanceDir))
            } else {
                privilegeBridge.executeHostCommand(
                    "${shellQuote(bin)} reset --dir ${shellQuote(instance.instanceDir)}",
                    preferGlobalMountNamespace = true,
                )
            }
            if (!res.isSuccess) {
                if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                    File(instance.instanceDir, "rootfs").deleteRecursively()
                    File(instance.instanceDir, "rootfs").mkdirs()
                }
                File(instance.instanceDir, "data").deleteRecursively()
                File(instance.instanceDir, "overlay").deleteRecursively()
                File(instance.instanceDir, "run").deleteRecursively()
                File(instance.instanceDir, "data").mkdirs()
                File(instance.instanceDir, "overlay/upper").mkdirs()
                File(instance.instanceDir, "overlay/work").mkdirs()
                File(instance.instanceDir, "run").mkdirs()
            }
            updateRuntimeState(instanceId) {
                VmRuntimeState(
                    instanceId = instanceId,
                    status = VmStatus.STOPPED,
                    lastMessage = if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                        "Rootless guest rootfs reset cleanly (will re-extract fresh on next Boot)"
                    } else {
                        "Guest /data and overlay reset cleanly"
                    },
                )
            }
            stopVmServiceIfIdle()
        }
    }

    suspend fun deleteInstance(instanceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val instance = instanceStore.getById(instanceId) ?: return@runCatching
            stopInstance(instanceId, forceKill = true)
            File(instance.instanceDir).deleteRecursively()
            instanceStore.delete(instanceId)
            _runtimeStates.value = _runtimeStates.value - instanceId
            stopVmServiceIfIdle()
        }
    }

    suspend fun execInGuest(instanceId: String, shellCommand: String): VmExecResult = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId)
            ?: return@withContext VmExecResult(1, "", "Instance not found")
        val bin = daemonBinaryPath()
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            return@withContext executeLocalBinary(
                listOf(
                    bin,
                    "exec-rootless",
                    "--dir",
                    instance.instanceDir,
                    "--loader",
                    loaderBinaryPath(),
                    "--guest-root",
                    if (instance.guestRootEnabled) "1" else "0",
                    "--cmd",
                    shellCommand,
                ),
            )
        }
        val cmd = "${shellQuote(bin)} exec --dir ${shellQuote(instance.instanceDir)} --cmd ${shellQuote(shellCommand)}"
        privilegeBridge.executeHostCommand(cmd, preferGlobalMountNamespace = true)
    }

    suspend fun installApkFromUri(instanceId: String, apkUri: Uri): VmExecResult = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId)
            ?: return@withContext VmExecResult(1, "", "Instance not found")
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            return@withContext VmExecResult(
                exitCode = 1,
                stdout = "",
                stderr = "Android .apk installation requires a full Android Framework (ART/Binder/SurfaceFlinger) inside a rooted Android container. In Rootless Alpine Linux mode, install native ARM64 Linux packages in Guest Shell with: apk update && apk add <package>.",
            )
        }
        val tmpDir = File(instance.instanceDir, "data/local/tmp").also { it.mkdirs() }
        val fileName = resolveFileName(apkUri)
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: "paradox_app.apk"
        val stagingFile = File(tmpDir, fileName)
        runCatching {
            context.contentResolver.openInputStream(apkUri)?.use { input ->
                stagingFile.outputStream().buffered(64 * 1024).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            } ?: error("Cannot read selected APK file")
        }.onFailure { err ->
            return@withContext VmExecResult(1, "", err.message ?: "Failed to stage APK")
        }
        installApkFromHostPath(instanceId, stagingFile.absolutePath, deleteAfter = true)
    }

    suspend fun installApkFromHostPath(
        instanceId: String,
        hostApkPath: String,
        deleteAfter: Boolean = false,
    ): VmExecResult = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId)
            ?: return@withContext VmExecResult(1, "", "Instance not found")
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            return@withContext VmExecResult(
                exitCode = 1,
                stdout = "",
                stderr = "Android .apk files require a rooted Android container; use 'apk add <pkg>' inside Alpine Guest Shell.",
            )
        }
        val src = File(hostApkPath)
        if (!src.exists()) return@withContext VmExecResult(1, "", "APK file not found: $hostApkPath")

        val guestTmpHostDir = File(instance.instanceDir, "data/local/tmp").also { it.mkdirs() }
        val target = File(guestTmpHostDir, src.name)
        if (src.absolutePath != target.absolutePath) {
            src.copyTo(target, overwrite = true)
        }
        val guestPath = "/data/local/tmp/${target.name}"
        val result = execInGuest(instanceId, "pm install -r -g ${shellQuote(guestPath)}")
        if (deleteAfter || src.absolutePath != target.absolutePath) {
            target.delete()
        }
        result
    }

    suspend fun listGuestApps(instanceId: String): List<GuestAppEntry> = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId) ?: return@withContext emptyList()
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            val res = execInGuest(instanceId, "/sbin/apk list -I")
            if (!res.isSuccess) return@withContext emptyList()
            return@withContext res.stdout.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { line ->
                    val pkg = line.substringBefore(' ')
                    val desc = line.substringAfter(' ', "")
                    GuestAppEntry(packageName = pkg, label = desc.ifBlank { pkg })
                }
                .toList()
        }
        val res = execInGuest(instanceId, "pm list packages -3")
        if (!res.isSuccess) return@withContext emptyList()
        res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { pkgLine ->
                val pkg = pkgLine.removePrefix("package:").trim()
                GuestAppEntry(packageName = pkg, label = pkg.substringAfterLast('.'))
            }
            .sortedBy { it.packageName }
            .toList()
    }

    suspend fun launchGuestApp(instanceId: String, packageName: String): VmExecResult {
        val instance = instanceStore.getById(instanceId)
            ?: return VmExecResult(1, "", "Instance not found")
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            return execInGuest(instanceId, "/sbin/apk info ${shellQuote(packageName.substringBeforeLast('-'))}")
        }
        return execInGuest(
            instanceId,
            "monkey -p ${shellQuote(packageName)} -c android.intent.category.LAUNCHER 1",
        )
    }

    suspend fun uninstallGuestApp(instanceId: String, packageName: String): VmExecResult {
        val instance = instanceStore.getById(instanceId)
            ?: return VmExecResult(1, "", "Instance not found")
        if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            return execInGuest(instanceId, "/sbin/apk del ${shellQuote(packageName.substringBeforeLast('-'))}")
        }
        return execInGuest(instanceId, "pm uninstall ${shellQuote(packageName)}")
    }

    suspend fun refreshInstanceStatus(instanceId: String): VmRuntimeState = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId)
            ?: return@withContext VmRuntimeState(instanceId, VmStatus.STOPPED)
        val bin = daemonBinaryPath()
        val res = if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
            executeLocalBinary(listOf(bin, "status", "--dir", instance.instanceDir))
        } else {
            privilegeBridge.executeHostCommand(
                "${shellQuote(bin)} status --dir ${shellQuote(instance.instanceDir)}",
                preferGlobalMountNamespace = true,
            )
        }
        val kv = VmProbeParser.parseKeyValues(res.stdout)
        val running = kv["running"] == "1"
        val pid = kv["pid"]?.toIntOrNull() ?: -1
        val rssKb = kv["rss_kb"]?.toLongOrNull() ?: 0L
        val threads = kv["threads"]?.toIntOrNull() ?: 0
        val bootDone = if (running) {
            if (instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX) {
                true
            } else {
                val prop = execInGuest(instanceId, "getprop sys.boot_completed")
                prop.isSuccess && prop.stdout.trim() == "1"
            }
        } else {
            false
        }
        val state = VmRuntimeState(
            instanceId = instanceId,
            status = if (running) VmStatus.RUNNING else VmStatus.STOPPED,
            initPid = pid,
            rssKb = rssKb,
            threads = threads,
            guestBootCompleted = bootDone,
            lastMessage = if (running) {
                when {
                    instance.runtimeMode == VmRuntimeMode.ROOTLESS_LINUX ->
                        "Rootless Linux guest running (PID $pid, ptrace + W^X loader)"
                    bootDone -> "Android guest booted (PID $pid)"
                    else -> "Guest init active (PID $pid — booting Android framework)"
                }
            } else {
                "Stopped"
            },
            bootLogTail = readBootLogTail(instance.instanceDir),
        )
        updateRuntimeState(instanceId) { state }
        state
    }

    fun framebufferPath(instance: VmInstance): String = File(instance.instanceDir, "run/fb0").absolutePath

    suspend fun getDiagnostics(instanceId: String): String = withContext(Dispatchers.IO) {
        val instance = instanceStore.getById(instanceId) ?: return@withContext "Instance not found"
        val state = refreshInstanceStatus(instanceId)
        val caps = _capabilities.value
        buildString {
            appendLine("=== Paradox VM Diagnostics ===")
            appendLine("Instance       : ${instance.name} (${instance.id})")
            appendLine("Runtime Mode   : ${instance.runtimeMode}")
            appendLine("ROM            : ${instance.romDisplayName} (${instance.androidVersion})")
            appendLine("Status         : ${state.status} (PID=${state.initPid}, RSS=${state.rssKb} KB, boot_completed=${state.guestBootCompleted})")
            appendLine("Resources      : RAM=${instance.ramMb} MB, CPU=${instance.cpuCores} cores, Storage=${instance.storageMb} MB")
            appendLine("Guest Root     : ${if (instance.guestRootEnabled) "ENABLED (guest-isolated only)" else "Disabled"}")
            appendLine("Host Privilege : ${caps.privilegeSource} (uid=${caps.uid})")
            appendLine("Kernel / Arch  : ${caps.kernel} / ${caps.arch}")
            appendLine("Container      : unshare=${caps.unsharePrivOk}(e=${caps.unsharePrivErrno}) mount=${caps.mountPrivOk} loop=${caps.loopControlOk}(e=${caps.loopErrno}) binderfs=${caps.binderFsOk}")
            appendLine("Rootless       : ptrace=${caps.ptraceOk}(e=${caps.ptraceErrno}) execmem=${caps.execMemOk}(e=${caps.execMemErrno}) rwx=${caps.rwxAnonOk} loader=${caps.loaderPresent}")
            if (state.bootLogTail.isNotBlank()) {
                appendLine("\n--- Guest Boot Log (tail) ---")
                appendLine(state.bootLogTail)
            }
        }
    }

    private suspend fun executeLocalBinary(args: List<String>): VmExecResult = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder(args).start()
            coroutineScope {
                val outDeferred = async { process.inputStream.bufferedReader().use { it.readText() } }
                val errDeferred = async { process.errorStream.bufferedReader().use { it.readText() } }
                val code = process.waitFor()
                VmExecResult(
                    exitCode = code,
                    stdout = outDeferred.await(),
                    stderr = errDeferred.await(),
                )
            }
        }.getOrElse { err ->
            VmExecResult(exitCode = 1, stdout = "", stderr = err.message ?: "Local binary execution failed")
        }
    }

    private fun readBootLogTail(instanceDir: String, maxChars: Int = 6000): String {
        val logFile = File(instanceDir, "run/boot.log")
        if (!logFile.exists()) return ""
        return runCatching {
            val text = logFile.readText()
            if (text.length > maxChars) text.takeLast(maxChars) else text
        }.getOrDefault("")
    }

    private fun ensureMonitorRunning() {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive) {
                val activeIds = _runtimeStates.value.values
                    .filter { it.status == VmStatus.RUNNING || it.status == VmStatus.BOOTING }
                    .map { it.instanceId }
                if (activeIds.isEmpty()) {
                    stopVmServiceIfIdle()
                    break
                }
                for (id in activeIds) {
                    refreshInstanceStatus(id)
                }
                delay(3000L)
            }
        }
    }

    private fun startVmForegroundService() {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ParadoxVmService::class.java).apply {
                    action = ParadoxVmService.ACTION_START
                },
            )
        }
    }

    private fun stopVmServiceIfIdle() {
        val anyActive = _runtimeStates.value.values.any {
            it.status == VmStatus.RUNNING || it.status == VmStatus.BOOTING
        }
        if (!anyActive) {
            monitorJob?.cancel()
            monitorJob = null
            runCatching {
                context.stopService(Intent(context, ParadoxVmService::class.java))
            }
        }
    }

    private fun updateRuntimeState(instanceId: String, updater: (VmRuntimeState?) -> VmRuntimeState) {
        val current = _runtimeStates.value
        _runtimeStates.value = current + (instanceId to updater(current[instanceId]))
    }

    private fun resolveFileName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun shellQuote(arg: String): String = "'${arg.replace("'", "'\"'\"'")}'"
}
