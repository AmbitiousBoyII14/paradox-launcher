/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import java.util.Locale

data class VmHostCapabilities(
    val hostUid: Int = -1,
    val arch: String = "unknown",
    val kernel: String = "unknown",
    val cpuCores: Int = 0,
    val totalRamMb: Long = 0,
    val availRamMb: Long = 0,
    val ptraceOk: Boolean = false,
    val ptraceErrno: Int = 0,
    val execMemOk: Boolean = false,
    val execMemErrno: Int = 0,
    val rwxAnonOk: Boolean = false,
    val loaderPresent: Boolean = false,
    val vbinderdPresent: Boolean = false,
    val guestFbPresent: Boolean = false,
    val servicemgrPresent: Boolean = false,
    val systemServerPresent: Boolean = false,
    val bionicToyboxPresent: Boolean = false,
    val dalvikvm64Present: Boolean = false,
    val unsharePrivOk: Boolean = false,
    val unshareUsernsOk: Boolean = false,
    val loopControlOk: Boolean = false,
    val kvmExists: Boolean = false,
    val kvmRw: Boolean = false,
    val overlayfsOk: Boolean = false,
    val erofsOk: Boolean = false,
    val binderfsOk: Boolean = false,
    val cgroupV2: Boolean = false,
    val probeError: String? = null,
) {
    val is64Bit: Boolean
        get() = arch.contains("aarch64") || arch.contains("arm64") || arch.contains("x86_64")

    val isArm32: Boolean
        get() = arch.contains("arm") && !arch.contains("64")

    val isRootlessReady: Boolean
        get() = (is64Bit || isArm32) && ptraceOk && execMemOk && loaderPresent

    val isFullMilestone1Ready: Boolean
        get() = isRootlessReady && vbinderdPresent && guestFbPresent

    val isFullMilestone2Ready: Boolean
        get() = isFullMilestone1Ready && servicemgrPresent

    val isFullMilestone3Ready: Boolean
        get() = isFullMilestone2Ready && systemServerPresent

    val statusSummary: String
        get() = when {
            probeError != null -> "Probe Error: $probeError"
            isFullMilestone3Ready -> "Milestone 8 Ready (Full-Screen Virtual Space + Rootless Android Sandbox)"
            isFullMilestone2Ready -> "Milestone 2 Ready (ptrace + W^X + /dev/binder v8 + Handle 0 + fb0)"
            isFullMilestone1Ready -> "Rootless Engine Ready (ptrace + W^X + vbinder + fb0)"
            isRootlessReady -> "Rootless Core Ready (ptrace + W^X)"
            else -> "Host Incompatible (64-bit + ptrace + W^X required)"
        }
}

enum class VmStatus {
    STOPPED,
    BOOTING,
    RUNNING,
    ERROR,
}

data class VmInstance(
    val id: String,
    val name: String,
    val romName: String = "Not Installed",
    val romSha256: String = "",
    val rootfsReady: Boolean = false,
    val guestRootEnabled: Boolean = true,
    val status: VmStatus = VmStatus.STOPPED,
    val pid: Int = -1,
    val vbinderRunning: Boolean = false,
    val vbinderPid: Int = -1,
    val servicemgrRunning: Boolean = false,
    val servicemgrPid: Int = -1,
    val systemServerRunning: Boolean = false,
    val systemServerPid: Int = -1,
    val compositorActive: Boolean = false,
    val rssKb: Long = 0,
    val guestOs: String = "",
    val displayWidth: Int = 540,
    val displayHeight: Int = 960,
    val lastError: String? = null,
)

data class VmRomPreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val arch: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val sizeLabel: String,
    val fileName: String,
)

data class VmShellEntry(
    val id: Long,
    val command: String,
    val output: String,
    val exitCode: Int,
    val durationMs: Long,
)

data class VbinderStatus(
    val online: Boolean = false,
    val brokerPid: Int = -1,
    val contextMgrPid: Int = 0,
    val serviceCount: Int = 0,
    val clientCount: Int = 0,
    val transactionCount: Long = 0,
    val uptimeSec: Long = 0,
    val services: List<String> = emptyList(),
    val handle0Services: List<String> = emptyList(),
    val error: String? = null,
)

data class VmPropertyEntry(
    val key: String,
    val value: String,
)

data class VmSelfTestStep(
    val index: Int,
    val title: String,
    val passed: Boolean,
    val detail: String,
    val durationMs: Long,
)

data class VmSelfTestReport(
    val timestampMs: Long,
    val steps: List<VmSelfTestStep>,
) {
    val allPassed: Boolean get() = steps.isNotEmpty() && steps.all { it.passed }
    val passedCount: Int get() = steps.count { it.passed }
}

data class FbTelemetry(
    val frameSeq: Long = 0,
    val guestPid: Long = 0,
    val guestUid: Long = 0,
    val active: Boolean = false,
    val flags: Long = 0,
)

data class SystemServerSnapshot(
    val online: Boolean = false,
    val dumpsys: String = "",
    val packages: List<String> = emptyList(),
    val processes: List<String> = emptyList(),
    val error: String? = null,
)

data class GuestAppEntry(
    val packageName: String,
    val label: String,
    val subtitle: String,
    val isBuiltIn: Boolean,
    val versionName: String = "4.0",
    val dexCount: Int = 1,
    val nativeAbis: List<String> = emptyList(),
    val apkPathInGuest: String = "",
    val mainActivity: String = "",
    val sizeBytes: Long = 0L,
    val artAppKey: String = "",
)

data class GuestAppLaunchResult(
    val packageName: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val durationMs: Long,
)

data class SurfaceWindowState(
    val active: Boolean = false,
    val frameSeq: Long = 0,
    val ownerPid: Int = 0,
    val title: String = "",
    val launchSeq: Int = 0,
    val launchReq: String = "",
)

data class SharedFileItem(
    val name: String,
    val sizeBytes: Long,
    val isDir: Boolean,
)

data class HostInstalledApp(
    val packageName: String,
    val label: String,
    val versionName: String,
    val sourceApkPath: String,
    val sizeBytes: Long,
    val splitApkPaths: List<String> = emptyList(),
)

data class VmSnapshotInfo(
    val fileName: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
)

fun formatRssLabel(rssKb: Long): String = when {
    rssKb <= 0L -> "—"
    rssKb < 1024L -> "${rssKb} KB"
    else -> String.format(Locale.US, "%.1f MB", rssKb / 1024.0)
}
