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

import app.lawnchair.paradox.vm.model.RomFormat
import app.lawnchair.paradox.vm.model.VmInstance
import app.lawnchair.paradox.vm.model.VmRuntimeMode
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
            ptrace_ok=1
            ptrace_errno=0
            execmem_ok=1
            execmem_errno=0
            rwx_anon_ok=1
        """.trimIndent()

        val caps = VmProbeParser.parseHostCapabilities(
            rawOutput = raw,
            privilegeSource = "Root (uid 0)",
            vineOsPackage = null,
            loaderPresent = true,
        )

        assertThat(caps.probed).isTrue()
        assertThat(caps.uid).isEqualTo(0)
        assertThat(caps.canBootNativeContainer).isTrue()
        assertThat(caps.canBootRootlessLinux).isTrue()
        assertThat(caps.binderFsOk).isTrue()
        assertThat(caps.overlayFsOk).isTrue()
        assertThat(caps.isLowMemoryDevice).isTrue()
        assertThat(caps.avfProtectedVmSupported).isTrue()
        assertThat(caps.readinessSummary).contains("Ready")
    }

    @Test
    fun probeParser_recognizesRootlessCapableUnrootedArm64Device() {
        val raw = """
            uid=11236
            euid=11236
            arch=aarch64
            kernel=5.10.246-android12-9
            cpu_cores=8
            total_ram_mb=3738
            avail_ram_mb=817
            aarch32=1
            loop_ok=0
            loop_errno=13
            binderfs_ok=0
            binderfs_errno=13
            unshare_priv_ok=0
            unshare_priv_errno=1
            mount_priv_ok=0
            mount_priv_errno=0
            ptrace_ok=1
            ptrace_errno=0
            execmem_ok=1
            execmem_errno=0
            rwx_anon_ok=1
        """.trimIndent()

        val caps = VmProbeParser.parseHostCapabilities(
            rawOutput = raw,
            privilegeSource = "Standard Shell (uid 11236)",
            vineOsPackage = null,
            loaderPresent = true,
        )

        assertThat(caps.probed).isTrue()
        assertThat(caps.canBootNativeContainer).isFalse()
        assertThat(caps.canBootRootlessLinux).isTrue()
        assertThat(caps.readinessSummary).contains("Rootless Linux Ready")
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
            ptrace_ok=0
            ptrace_errno=1
            execmem_ok=0
            execmem_errno=13
        """.trimIndent()

        val caps = VmProbeParser.parseHostCapabilities(
            rawOutput = raw,
            privilegeSource = "Shizuku ADB (uid 2000)",
            vineOsPackage = "com.hexadecinull.vineos",
            loaderPresent = false,
        )

        assertThat(caps.probed).isTrue()
        assertThat(caps.canBootNativeContainer).isFalse()
        assertThat(caps.canBootRootlessLinux).isFalse()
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
            romId = "alpine-arm64-3.21.10",
            romDisplayName = "Alpine Linux 3.21.10 ARM64",
            androidVersion = "Linux",
            systemImagePath = "/tmp/rootfs.tar.gz",
            instanceDir = "/tmp/vm-12345678",
            runtimeMode = VmRuntimeMode.ROOTLESS_LINUX,
            ramMb = 768,
            cpuCores = 2,
            guestRootEnabled = true,
        )
        store1.upsert(instance)

        val store2 = VmInstanceStore(file)
        val loaded = store2.getById("vm-12345678")
        assertThat(loaded).isNotNull()
        assertThat(loaded!!.guestRootEnabled).isTrue()
        assertThat(loaded.runtimeMode).isEqualTo(VmRuntimeMode.ROOTLESS_LINUX)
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

    @Test
    fun alpineOtaParser_parsesOfficialYamlMetadata() {
        val yaml = """
            ---
            -
              arch: aarch64
              branch: v3.21
              file: alpine-minirootfs-3.21.10-aarch64.tar.gz
              flavor: alpine-minirootfs
              sha256: fc957a820e80660eec7c1dde2b619385f153f1c04d0eb537449eb6b6c24ba107
              size: 3831092
              version: 3.21.10
        """.trimIndent()

        val entry = AlpineOtaParser.parseMiniRootfs(yaml, VmRomManager.ALPINE_ARM64_BASE_URL)
        assertThat(entry).isNotNull()
        assertThat(entry!!.version).isEqualTo("3.21.10")
        assertThat(entry.sizeBytes).isEqualTo(3831092L)
        assertThat(entry.sha256).startsWith("fc957a820e")
        assertThat(entry.downloadUrl).endsWith("/alpine-minirootfs-3.21.10-aarch64.tar.gz")
    }

    @Test
    fun romInspector_detectsVirtualMasterZipAndRootlessTarGzAndSparseImg() {
        // 1. Virtual Master proprietary ROM ZIP
        val vmZip = File(tempFolder.root, "rom_11_0_0_1033_3262.zip")
        ZipOutputStream(vmZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write("{}".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("rom.img"))
            zos.write(ByteArray(32) { 0x42 })
            zos.closeEntry()
        }
        val vmResult = RomInspector.inspectFile(vmZip, "rom_11_0_0_1033_3262.zip")
        assertThat(vmResult.format).isEqualTo(RomFormat.VIRTUAL_MASTER_PROPRIETARY)
        assertThat(vmResult.note).contains("Virtual Master")

        // 2. Gzip rootfs archive
        val gzFile = File(tempFolder.root, "alpine-minirootfs.tar.gz")
        GZIPOutputStream(gzFile.outputStream()).use { it.write("test".toByteArray()) }
        val gzResult = RomInspector.inspectFile(gzFile, "alpine-minirootfs.tar.gz")
        assertThat(gzResult.format).isEqualTo(RomFormat.LINUX_ROOTFS_TAR_GZ)

        // 3. Android sparse image magic 0xED26FF3A
        val sparseFile = File(tempFolder.root, "system.img")
        sparseFile.writeBytes(byteArrayOf(0x3A, 0xFF.toByte(), 0x26, 0xED.toByte(), 0, 0, 0, 0))
        val sparseResult = RomInspector.inspectFile(sparseFile, "system.img")
        assertThat(sparseResult.format).isEqualTo(RomFormat.ANDROID_IMAGE)
    }

    @Test
    fun rootfsTarExtractor_extractsRegularFilesAndSymlinksAndBlocksTraversal() {
        val tarGz = File(tempFolder.root, "sample.tar.gz")
        val tarBytes = ByteArrayOutputStream().apply {
            write(createTarEntry("etc/alpine-release", "3.21.10\n".toByteArray(), '0', ""))
            write(createTarEntry("bin/sh", ByteArray(0), '2', "/bin/busybox"))
            write(createTarEntry("../../evil.txt", "blocked".toByteArray(), '0', ""))
            write(ByteArray(1024)) // EOF blocks
        }.toByteArray()
        GZIPOutputStream(tarGz.outputStream()).use { it.write(tarBytes) }

        val dest = File(tempFolder.root, "rootfs")
        RootfsTarExtractor.extractTarGz(tarGz, dest, hostname = "vm-unit")

        assertThat(File(dest, "etc/alpine-release").readText()).isEqualTo("3.21.10\n")
        assertThat(File(dest, "etc/resolv.conf").readText()).contains("nameserver 1.1.1.1")
        assertThat(File(dest, "etc/hostname").readText().trim()).isEqualTo("vm-unit")
        assertThat(Files.isSymbolicLink(File(dest, "bin/sh").toPath())).isTrue()
        assertThat(Files.readSymbolicLink(File(dest, "bin/sh").toPath()).toString()).isEqualTo("/bin/busybox")
        assertThat(File(tempFolder.root, "evil.txt").exists()).isFalse()
    }

    private fun createTarEntry(name: String, content: ByteArray, typeFlag: Char, linkName: String): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header, 0)
        "0000755\u0000".toByteArray().copyInto(header, 100)
        "0000000\u0000".toByteArray().copyInto(header, 108)
        "0000000\u0000".toByteArray().copyInto(header, 116)
        "%011o\u0000".format(content.size).toByteArray().copyInto(header, 124)
        "00000000000\u0000".toByteArray().copyInto(header, 136)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag.code.toByte()
        linkName.toByteArray().copyInto(header, 157)
        "ustar\u0000".toByteArray().copyInto(header, 257)
        "00".toByteArray().copyInto(header, 263)

        var sum = 0
        for (b in header) sum += (b.toInt() and 0xFF)
        "%06o\u0000 ".format(sum).toByteArray().copyInto(header, 148)

        val out = ByteArrayOutputStream()
        out.write(header)
        out.write(content)
        val rem = content.size % 512
        if (rem != 0) out.write(ByteArray(512 - rem))
        return out.toByteArray()
    }
}
