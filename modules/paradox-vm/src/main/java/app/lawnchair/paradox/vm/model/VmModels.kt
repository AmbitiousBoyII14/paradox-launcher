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

package app.lawnchair.paradox.vm.model

import kotlinx.serialization.Serializable

@Serializable
enum class VmStatus {
    STOPPED,
    BOOTING,
    RUNNING,
    ERROR,
}

@Serializable
data class VmInstance(
    val id: String,
    val name: String,
    val romId: String,
    val romDisplayName: String,
    val androidVersion: String,
    val systemImagePath: String,
    val vendorImagePath: String? = null,
    val instanceDir: String,
    val ramMb: Int = 1024,
    val cpuCores: Int = 2,
    val storageMb: Int = 4096,
    val displayWidth: Int = 720,
    val displayHeight: Int = 1280,
    /**
     * Guest-only root inside the virtual container's writable overlay.
     * Completely separate from host root; toggling this off removes the guest su overlay.
     */
    val guestRootEnabled: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = System.currentTimeMillis(),
)

data class VmRuntimeState(
    val instanceId: String,
    val status: VmStatus = VmStatus.STOPPED,
    val initPid: Int = -1,
    val rssKb: Long = 0L,
    val threads: Int = 0,
    val guestBootCompleted: Boolean = false,
    val lastMessage: String = "",
    val bootLogTail: String = "",
)

@Serializable
data class VmRomImage(
    val id: String,
    val displayName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val variant: String,
    val arch: String,
    val systemUrl: String = "",
    val systemSha256: String = "",
    val systemSizeBytes: Long = 0L,
    val vendorUrl: String = "",
    val vendorSha256: String = "",
    val vendorSizeBytes: Long = 0L,
    val localSystemPath: String? = null,
    val localVendorPath: String? = null,
    val isLocalImport: Boolean = false,
    val sourceLabel: String = "Local",
) {
    val isReady: Boolean
        get() = !localSystemPath.isNullOrBlank()
}

data class RomDownloadState(
    val romId: String,
    val stage: String,
    val bytesRead: Long,
    val totalBytes: Long,
    val inProgress: Boolean = true,
    val error: String? = null,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

@Serializable
data class VmHostCapabilities(
    val probed: Boolean = false,
    val uid: Int = -1,
    val euid: Int = -1,
    val arch: String = "",
    val kernel: String = "",
    val cpuCores: Int = 4,
    val totalRamMb: Long = 0L,
    val availRamMb: Long = 0L,
    val supportsAarch32: Boolean = false,
    val loopControlOk: Boolean = false,
    val loopErrno: Int = 0,
    val loopPrefix: String = "/dev/block/loop",
    val binderFsOk: Boolean = false,
    val binderFsErrno: Int = 0,
    val overlayFsOk: Boolean = false,
    val erofsOk: Boolean = false,
    val cgroupV2: Boolean = false,
    val cgroupV1: Boolean = false,
    val unsharePrivOk: Boolean = false,
    val unsharePrivErrno: Int = 0,
    val mountPrivOk: Boolean = false,
    val mountPrivErrno: Int = 0,
    val unshareUserNsOk: Boolean = false,
    val unshareUserNsErrno: Int = 0,
    val kvmExists: Boolean = false,
    val kvmRw: Boolean = false,
    val avfVmSupported: Boolean = false,
    val avfProtectedVmSupported: Boolean = false,
    val selinuxEnforcing: Boolean = true,
    val ashmemExists: Boolean = false,
    val privilegeSource: String = "Unchecked",
    val vineOsInstalled: Boolean = false,
    val vineOsPackage: String? = null,
    val probeError: String? = null,
) {
    /**
     * True only when the empirical kernel probe confirmed all mandatory container primitives
     * (namespace unshare + private mount + loop block device control).
     */
    val canBootNativeContainer: Boolean
        get() = probed && unsharePrivOk && mountPrivOk && loopControlOk

    val isLowMemoryDevice: Boolean
        get() = totalRamMb in 1L..4608L

    val readinessSummary: String
        get() = when {
            !probed -> "Tap Probe Host to verify kernel virtualization capabilities"
            canBootNativeContainer && binderFsOk ->
                "Ready — Native ARM64 container boot supported (BinderFS + Namespaces + Loop)"
            canBootNativeContainer ->
                "Ready (legacy binder) — Container boot supported; BinderFS unavailable on this kernel"
            uid == 2000 ->
                "Blocked under Shizuku ADB (uid 2000): unshare errno=$unsharePrivErrno, loop errno=$loopErrno. Root host (uid 0) required for container mount/unshare."
            else ->
                "Host lacks CAP_SYS_ADMIN (uid=$uid, unshare errno=$unsharePrivErrno, loop errno=$loopErrno). Normal launcher stays unaffected."
        }
}

data class GuestAppEntry(
    val packageName: String,
    val label: String = packageName,
)

data class VmExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val isSuccess: Boolean
        get() = exitCode == 0

    val combinedOutput: String
        get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trimEnd())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(stderr.trimEnd())
            }
        }
}
