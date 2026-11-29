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

import app.lawnchair.paradox.vm.model.CompanionAppInfo
import app.lawnchair.paradox.vm.model.VmHostCapabilities

object VmProbeParser {
    fun parseKeyValues(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (key.isNotEmpty()) out[key] = value
            }
        }
        return out
    }

    fun parseHostCapabilities(
        rawOutput: String,
        privilegeSource: String,
        vineOsPackage: String?,
        loaderPresent: Boolean = false,
        installedCompanions: List<CompanionAppInfo> = emptyList(),
        error: String? = null,
    ): VmHostCapabilities {
        val kv = parseKeyValues(rawOutput)
        if (kv.isEmpty()) {
            return VmHostCapabilities(
                probed = false,
                loaderPresent = loaderPresent,
                privilegeSource = privilegeSource,
                vineOsInstalled = vineOsPackage != null,
                vineOsPackage = vineOsPackage,
                installedCompanions = installedCompanions,
                probeError = error ?: "Empty probe output",
            )
        }
        fun intVal(k: String, default: Int = 0): Int = kv[k]?.toIntOrNull() ?: default
        fun longVal(k: String, default: Long = 0L): Long = kv[k]?.toLongOrNull() ?: default
        fun boolVal(k: String): Boolean = kv[k] == "1" || kv[k].equals("true", ignoreCase = true)

        return VmHostCapabilities(
            probed = true,
            uid = intVal("uid", -1),
            euid = intVal("euid", -1),
            arch = kv["arch"].orEmpty(),
            kernel = kv["kernel"].orEmpty(),
            cpuCores = intVal("cpu_cores", 4).coerceAtLeast(1),
            totalRamMb = longVal("total_ram_mb", 0L),
            availRamMb = longVal("avail_ram_mb", 0L),
            supportsAarch32 = boolVal("aarch32"),
            loopControlOk = boolVal("loop_ok"),
            loopErrno = intVal("loop_errno", 0),
            loopPrefix = kv["loop_prefix"].orEmpty().ifEmpty { "/dev/block/loop" },
            binderFsOk = boolVal("binderfs_ok"),
            binderFsErrno = intVal("binderfs_errno", 0),
            overlayFsOk = boolVal("overlayfs_ok"),
            erofsOk = boolVal("erofs_ok"),
            cgroupV2 = boolVal("cgroup_v2"),
            cgroupV1 = boolVal("cgroup_v1"),
            unsharePrivOk = boolVal("unshare_priv_ok"),
            unsharePrivErrno = intVal("unshare_priv_errno", 0),
            mountPrivOk = boolVal("mount_priv_ok"),
            mountPrivErrno = intVal("mount_priv_errno", 0),
            unshareUserNsOk = boolVal("unshare_userns_ok"),
            unshareUserNsErrno = intVal("unshare_userns_errno", 0),
            kvmExists = boolVal("kvm_exists"),
            kvmRw = boolVal("kvm_rw"),
            avfVmSupported = boolVal("avf_vm"),
            avfProtectedVmSupported = boolVal("avf_pvm"),
            selinuxEnforcing = boolVal("selinux_enforcing"),
            ashmemExists = boolVal("ashmem_exists"),
            ptraceOk = boolVal("ptrace_ok"),
            ptraceErrno = intVal("ptrace_errno", 0),
            execMemOk = boolVal("execmem_ok"),
            execMemErrno = intVal("execmem_errno", 0),
            rwxAnonOk = boolVal("rwx_anon_ok"),
            loaderPresent = loaderPresent,
            privilegeSource = privilegeSource,
            vineOsInstalled = vineOsPackage != null,
            vineOsPackage = vineOsPackage,
            installedCompanions = installedCompanions,
            probeError = error,
        )
    }
}

/**
 * Resource allocation guardrails tailored for ARM64 phones including 4 GB RAM devices.
 * Prevents a guest Android container from starving the host Paradox Launcher process.
 */
object VmResourcePolicy {
    data class AllocationGuidance(
        val recommendedRamMb: Int,
        val maxSafeRamMb: Int,
        val recommendedCpuCores: Int,
        val maxCpuCores: Int,
        val recommendedWidth: Int,
        val recommendedHeight: Int,
        val warningMessage: String?,
    )

    fun guidanceForHost(totalRamMb: Long, hostCpuCores: Int): AllocationGuidance {
        val cores = hostCpuCores.coerceAtLeast(1)
        return when {
            totalRamMb <= 0L -> AllocationGuidance(
                recommendedRamMb = 1024,
                maxSafeRamMb = 2048,
                recommendedCpuCores = (cores / 2).coerceIn(1, 4),
                maxCpuCores = cores,
                recommendedWidth = 720,
                recommendedHeight = 1280,
                warningMessage = null,
            )
            totalRamMb <= 4608L -> {
                // 4 GB RAM device: keep guest at 768-1024 MB and 720p to prevent host launcher OOM
                val maxSafe = ((totalRamMb * 45) / 100).toInt().coerceIn(512, 1792)
                AllocationGuidance(
                    recommendedRamMb = 768.coerceAtMost(maxSafe),
                    maxSafeRamMb = maxSafe,
                    recommendedCpuCores = (cores / 2).coerceIn(1, 2),
                    maxCpuCores = (cores - 1).coerceAtLeast(1),
                    recommendedWidth = 720,
                    recommendedHeight = 1280,
                    warningMessage = "4 GB RAM device detected (${totalRamMb} MB). Recommended: 768 MB–1024 MB guest RAM, 720p display, 1 running instance at a time.",
                )
            }
            totalRamMb <= 6656L -> AllocationGuidance(
                recommendedRamMb = 1536,
                maxSafeRamMb = ((totalRamMb * 50) / 100).toInt().coerceIn(1024, 3072),
                recommendedCpuCores = (cores / 2).coerceIn(2, 4),
                maxCpuCores = cores,
                recommendedWidth = 720,
                recommendedHeight = 1280,
                warningMessage = null,
            )
            else -> AllocationGuidance(
                recommendedRamMb = 2048,
                maxSafeRamMb = ((totalRamMb * 55) / 100).toInt().coerceIn(1536, 4096),
                recommendedCpuCores = (cores / 2).coerceIn(2, 4),
                maxCpuCores = cores,
                recommendedWidth = 1080,
                recommendedHeight = 1920,
                warningMessage = null,
            )
        }
    }

    fun clampRamMb(requestedRamMb: Int, totalRamMb: Long): Int {
        val maxSafe = guidanceForHost(totalRamMb, 4).maxSafeRamMb
        return requestedRamMb.coerceIn(512, maxSafe)
    }

    fun clampCpuCores(requestedCores: Int, hostCpuCores: Int): Int {
        val max = hostCpuCores.coerceAtLeast(1)
        return requestedCores.coerceIn(1, max)
    }

    fun isRomArchCompatible(romArch: String, hostAbis: List<String>): Boolean {
        val normalized = romArch.lowercase()
        val hasArm64 = hostAbis.any { it.equals("arm64-v8a", ignoreCase = true) }
        val hasArm32 = hostAbis.any { it.startsWith("armeabi", ignoreCase = true) }
        val hasX8664 = hostAbis.any { it.equals("x86_64", ignoreCase = true) }
        return when {
            normalized.contains("arm64") || normalized.contains("aarch64") -> hasArm64
            normalized.contains("armeabi") || normalized == "arm" -> hasArm32 || hasArm64
            normalized.contains("x86_64") -> hasX8664
            else -> true
        }
    }
}
