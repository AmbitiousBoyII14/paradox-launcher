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

import app.lawnchair.paradox.vm.model.VmInstance
import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ParadoxVmEngineUnitTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun probeParser_recognizesReadyRootedArm64Android15Host() {
        val raw = """
            uid=0
            euid=0
            arch=aarch64
            kernel=6.6.30-android15-8
            cpu_cores=8
            total_ram_mb=3890
            avail_ram_mb=1640
            aarch32=0
            loop_ok=1
            loop_errno=0
            loop_prefix=/dev/block/loop
            binderfs_ok=1
            binderfs_errno=0
            overlayfs_ok=1
            erofs_ok=1
            cgroup_v2=1
            cgroup_v1=0
            unshare_priv_ok=1
            unshare_priv_errno=0
            mount_priv_ok=1
            mount_priv_errno=0
            unshare_userns_ok=0
            unshare_userns_errno=1
            kvm_exists=0
            kvm_rw=0
            avf_vm=1
            avf_pvm=1
            selinux_enforcing=1
            ashmem_exists=0
        """.trimIndent()

        val caps = VmProbeParser.parseHostCapabilities(
            rawOutput = raw,
            privilegeSource = "Root (uid 0)",
            vineOsPackage = null,
        )

        assertThat(caps.probed).isTrue()
        assertThat(caps.uid).isEqualTo(0)
        assertThat(caps.canBootNativeContainer).isTrue()
        assertThat(caps.binderFsOk).isTrue()
        assertThat(caps.overlayFsOk).isTrue()
        assertThat(caps.isLowMemoryDevice).isTrue()
        assertThat(caps.avfProtectedVmSupported).isTrue()
        assertThat(caps.readinessSummary).contains("Ready")
    }

    @Test
    fun probeParser_reportsBlockedShizukuAdbHonestly() {
        val raw = """
            uid=2000
            euid=2000
            arch=aarch64
            kernel=6.6.30-android15-8
            cpu_cores=8
            total_ram_mb=4096
            avail_ram_mb=1800
            loop_ok=0
            loop_errno=13
            binderfs_ok=0
            binderfs_errno=13
            unshare_priv_ok=0
            unshare_priv_errno=1
            mount_priv_ok=0
            mount_priv_errno=0
        """.trimIndent()

        val caps = VmProbeParser.parseHostCapabilities(
            rawOutput = raw,
            privilegeSource = "Shizuku ADB (uid 2000)",
            vineOsPackage = "com.hexadecinull.vineos",
        )

        assertThat(caps.probed).isTrue()
        assertThat(caps.canBootNativeContainer).isFalse()
        assertThat(caps.vineOsInstalled).isTrue()
        assertThat(caps.readinessSummary).contains("Blocked under Shizuku ADB")
    }

    @Test
    fun resourcePolicy_protects4GbRamDevices() {
        val guidance = VmResourcePolicy.guidanceForHost(totalRamMb = 3900L, hostCpuCores = 8)
        assertThat(guidance.recommendedRamMb).isEqualTo(768)
        assertThat(guidance.maxSafeRamMb).isAtMost(1792)
        assertThat(guidance.recommendedWidth).isEqualTo(720)
        assertThat(guidance.warningMessage).contains("4 GB RAM")

        assertThat(VmResourcePolicy.clampRamMb(requestedRamMb = 4096, totalRamMb = 3900L))
            .isEqualTo(guidance.maxSafeRamMb)
        assertThat(VmResourcePolicy.clampCpuCores(requestedCores = 16, hostCpuCores = 4))
            .isEqualTo(4)
    }

    @Test
    fun instanceStore_persistsAndReloadsGuestRootIsolatedFlag() {
        val file = File(tempFolder.root, "instances.json")
        val store1 = VmInstanceStore(file)
        val instance = VmInstance(
            id = "vm-12345678",
            name = "Test Guest",
            romId = "waydroid-arm64-vanilla-20.0",
            romDisplayName = "Android 13 Vanilla",
            androidVersion = "13",
            systemImagePath = "/tmp/system.img",
            instanceDir = "/tmp/vm-12345678",
            ramMb = 768,
            cpuCores = 2,
            guestRootEnabled = true,
        )
        store1.upsert(instance)

        val store2 = VmInstanceStore(file)
        val loaded = store2.getById("vm-12345678")
        assertThat(loaded).isNotNull()
        assertThat(loaded!!.guestRootEnabled).isTrue()
        assertThat(loaded.ramMb).isEqualTo(768)

        store2.delete("vm-12345678")
        assertThat(store2.getById("vm-12345678")).isNull()
    }

    @Test
    fun waydroidOtaParser_parsesRealOtaJsonPayload() {
        val sample = """
            {
              "response": [
                {
                  "datetime": 1790477549,
                  "filename": "lineage-20.0-20260927-VANILLA-waydroid_arm64-system.zip",
                  "id": "5fb8179ed4455f45919c5a2bfbfdd1591619295994ad321217f03bb1dcfc53a7",
                  "romtype": "VANILLA",
                  "size": 912267974,
                  "url": "https://sourceforge.net/projects/waydroid/files/test.zip/download",
                  "version": "20.0"
                }
              ]
            }
        """.trimIndent()

        val entry = WaydroidOtaParser.parseLatest(sample)
        assertThat(entry).isNotNull()
        assertThat(entry!!.version).isEqualTo("20.0")
        assertThat(entry.romtype).isEqualTo("VANILLA")
        assertThat(entry.size).isEqualTo(912267974L)
    }
}
