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

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.lawnchair.paradox.vm.model.RomDownloadState
import app.lawnchair.paradox.vm.model.RomFormat
import app.lawnchair.paradox.vm.model.VmRomImage
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

object WaydroidOtaParser {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class OtaEntry(
        val datetime: Long = 0L,
        val filename: String = "",
        val id: String = "",
        val romtype: String = "",
        val size: Long = 0L,
        val url: String = "",
        val version: String = "",
    )

    @Serializable
    private data class OtaResponse(
        val response: List<OtaEntry> = emptyList(),
    )

    fun parseLatest(rawJson: String): OtaEntry? = runCatching {
        json.decodeFromString<OtaResponse>(rawJson).response.firstOrNull()
    }.getOrNull()
}

object AlpineOtaParser {
    data class AlpineEntry(
        val version: String,
        val fileName: String,
        val sha256: String,
        val sizeBytes: Long,
        val downloadUrl: String,
    )

    fun parseMiniRootfs(rawYaml: String, baseUrl: String): AlpineEntry? {
        val blocks = rawYaml.split(Regex("(?m)^-\\s*$"))
        for (block in blocks) {
            val kv = LinkedHashMap<String, String>()
            block.lineSequence().forEach { line ->
                val trimmed = line.trim()
                val idx = trimmed.indexOf(':')
                if (idx > 0 && !trimmed.startsWith("#")) {
                    val key = trimmed.substring(0, idx).trim()
                    val value = trimmed.substring(idx + 1).trim().trim('"', '\'')
                    kv[key] = value
                }
            }
            if (kv["flavor"] == "alpine-minirootfs" && !kv["file"].isNullOrBlank()) {
                val file = kv["file"].orEmpty()
                val version = kv["version"].orEmpty().ifBlank { "3.21" }
                val sha256 = kv["sha256"].orEmpty()
                val size = kv["size"]?.toLongOrNull() ?: 0L
                val cleanBase = baseUrl.trimEnd('/')
                return AlpineEntry(
                    version = version,
                    fileName = file,
                    sha256 = sha256,
                    sizeBytes = size,
                    downloadUrl = "$cleanBase/$file",
                )
            }
        }
        return null
    }
}

object RomInspector {
    data class InspectionResult(
        val format: RomFormat,
        val note: String,
    )

    private val virtualMasterNameRegex = Regex("^rom_\\d+_\\d+.*\\.zip$", RegexOption.IGNORE_CASE)

    fun inspectFile(file: File, originalFileName: String): InspectionResult {
        val lower = originalFileName.lowercase()
        val header = ByteArray(2048)
        val bytesRead = runCatching {
            file.inputStream().use { it.read(header) }
        }.getOrDefault(0)

        if (bytesRead >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return InspectionResult(
                format = RomFormat.LINUX_ROOTFS_TAR_GZ,
                note = "Rootless Ready — Linux rootfs archive (boots without host root via ptrace + W^X loader).",
            )
        }

        // Android sparse image magic 0xED26FF3A (little-endian: 3A FF 26 ED)
        if (bytesRead >= 4 &&
            header[0] == 0x3A.toByte() &&
            header[1] == 0xFF.toByte() &&
            header[2] == 0x26.toByte() &&
            header[3] == 0xED.toByte()
        ) {
            return InspectionResult(
                format = RomFormat.ANDROID_IMAGE,
                note = "Android sparse system image — requires host root (uid 0) for container loop-mount.",
            )
        }

        // Raw ext4 superblock magic 0xEF53 at byte offset 0x438 (1080)
        if (bytesRead >= 1082 && header[1080] == 0x53.toByte() && header[1081] == 0xEF.toByte()) {
            return InspectionResult(
                format = RomFormat.ANDROID_IMAGE,
                note = "Raw ext4 filesystem image — requires host root (uid 0) for container loop-mount.",
            )
        }

        // EROFS magic 0xE0F5E1E2 at byte offset 0x400 (1024)
        if (bytesRead >= 1028 &&
            header[1024] == 0xE2.toByte() &&
            header[1025] == 0xE1.toByte() &&
            header[1026] == 0xF5.toByte() &&
            header[1027] == 0xE0.toByte()
        ) {
            return InspectionResult(
                format = RomFormat.ANDROID_IMAGE,
                note = "EROFS filesystem image — requires host root (uid 0) for container loop-mount.",
            )
        }

        // ZIP archive inspection (distinguish Virtual Master proprietary packages from Waydroid / VineOS)
        if (bytesRead >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()) {
            val zipCheck = runCatching {
                ZipFile(file).use { zf ->
                    val names = zf.entries().toList().map { it.name.lowercase() }
                    val hasSystemOrRootfs = names.any {
                        it.endsWith("system.img") || it.endsWith("rootfs.img")
                    }
                    val hasVmRomImgs = names.any { it == "rom.img" || it == "rom1.img" || it.endsWith("/rom.img") }
                    val hasManifest = names.any { it == "manifest.json" || it.endsWith("/manifest.json") }
                    when {
                        virtualMasterNameRegex.matches(lower) || (hasVmRomImgs && !hasSystemOrRootfs) ->
                            InspectionResult(
                                format = RomFormat.VIRTUAL_MASTER_PROPRIETARY,
                                note = "Virtual Master proprietary XOR-encrypted ROM ($originalFileName) — not a mountable ext4 Android image or rootless Linux rootfs. Use Alpine ARM64 (Rootless) on unrooted devices or Waydroid ARM64 on rooted devices.",
                            )
                        hasSystemOrRootfs || (hasManifest && names.any { it.endsWith(".img") }) ->
                            InspectionResult(
                                format = RomFormat.ANDROID_IMAGE,
                                note = "Android container ROM archive — requires host root (uid 0) for container loop-mount.",
                            )
                        else ->
                            InspectionResult(
                                format = RomFormat.UNKNOWN,
                                note = "ZIP archive does not contain a standard system.img or rootfs.img.",
                            )
                    }
                }
            }.getOrNull()
            if (zipCheck != null) return zipCheck
        }

        if (virtualMasterNameRegex.matches(lower)) {
            return InspectionResult(
                format = RomFormat.VIRTUAL_MASTER_PROPRIETARY,
                note = "Virtual Master proprietary ROM ($originalFileName) — incompatible with AOSP container & rootless Linux runtimes.",
            )
        }

        return InspectionResult(
            format = RomFormat.UNKNOWN,
            note = "Unrecognized ROM format ($originalFileName). Expected Alpine .tar.gz (rootless) or ext4/sparse/Waydroid .img/.zip (rooted).",
        )
    }
}

/**
 * Pure-Kotlin POSIX USTAR/PAX .tar.gz extractor for rootless Linux rootfs packages.
 * Requires no external tar binary or host root privileges and blocks path traversal attacks.
 */
object RootfsTarExtractor {
    fun extractTarGz(tarGzFile: File, destDir: File, hostname: String = "paradox-vm") {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalFile
        val pendingHardLinks = mutableListOf<Pair<File, String>>()

        GZIPInputStream(BufferedInputStream(tarGzFile.inputStream(), 64 * 1024)).use { gis ->
            val header = ByteArray(512)
            var paxPath: String? = null
            var paxLinkPath: String? = null

            while (true) {
                val read = readFullyOrEof(gis, header, 512)
                if (read == 0 || isAllZero(header)) break
                if (read < 512) throw EOFException("Truncated tar header")

                val rawName = readTarString(header, 0, 100)
                val prefix = readTarString(header, 345, 155)
                val fullName = paxPath ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                val mode = parseOctal(header, 100, 8).toInt()
                val size = parseOctal(header, 124, 12)
                val typeFlag = header[156].toInt().toChar()
                val linkName = paxLinkPath ?: readTarString(header, 157, 100)

                paxPath = null
                paxLinkPath = null

                if (typeFlag == 'x' || typeFlag == 'g') {
                    val paxBytes = readExactBytes(gis, size.toInt())
                    skipPadding(gis, size)
                    if (typeFlag == 'x') {
                        val attrs = parsePaxRecords(String(paxBytes, Charsets.UTF_8))
                        paxPath = attrs["path"]
                        paxLinkPath = attrs["linkpath"]
                    }
                    continue
                }

                if (typeFlag == 'L' || typeFlag == 'K') {
                    val longBytes = readExactBytes(gis, size.toInt())
                    skipPadding(gis, size)
                    val value = String(longBytes, Charsets.UTF_8).trimEnd('\u0000')
                    if (typeFlag == 'L') paxPath = value else paxLinkPath = value
                    continue
                }

                val cleanRel = fullName.removePrefix("./").trimStart('/')
                if (cleanRel.isEmpty()) {
                    skipFully(gis, size)
                    skipPadding(gis, size)
                    continue
                }

                val outFile = File(destCanonical, cleanRel)
                val outNormalized = outFile.toPath().normalize()
                if (!outNormalized.startsWith(destCanonical.toPath())) {
                    skipFully(gis, size)
                    skipPadding(gis, size)
                    continue
                }

                when (typeFlag) {
                    '5' -> {
                        outFile.mkdirs()
                        skipFully(gis, size)
                    }
                    '2' -> {
                        outFile.parentFile?.mkdirs()
                        if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                            Files.deleteIfExists(outFile.toPath())
                        }
                        Files.createSymbolicLink(outFile.toPath(), Paths.get(linkName))
                        skipFully(gis, size)
                    }
                    '1' -> {
                        outFile.parentFile?.mkdirs()
                        pendingHardLinks += (outFile to linkName.removePrefix("./").trimStart('/'))
                        skipFully(gis, size)
                    }
                    '0', '\u0000' -> {
                        outFile.parentFile?.mkdirs()
                        if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                            Files.deleteIfExists(outFile.toPath())
                        }
                        outFile.outputStream().buffered(64 * 1024).use { out ->
                            copyLimited(gis, out, size)
                        }
                        applyFileMode(outFile, mode)
                    }
                    else -> {
                        skipFully(gis, size)
                    }
                }
                skipPadding(gis, size)
            }
        }

        // Resolve hard links after all regular files exist
        for ((destLink, targetRel) in pendingHardLinks) {
            val src = File(destCanonical, targetRel)
            if (src.exists()) {
                Files.deleteIfExists(destLink.toPath())
                runCatching {
                    Files.createLink(destLink.toPath(), src.toPath())
                }.onFailure {
                    src.copyTo(destLink, overwrite = true)
                    destLink.setExecutable(src.canExecute(), false)
                }
            }
        }

        // Seed DNS & hostname inside guest /etc so apk and network tools work immediately on Android
        val etcDir = File(destCanonical, "etc").also { it.mkdirs() }
        val resolv = File(etcDir, "resolv.conf")
        if (!resolv.exists() || resolv.length() == 0L) {
            resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }
        File(etcDir, "hostname").writeText("$hostname\n")
        File(destCanonical, "root").mkdirs()
        File(destCanonical, "tmp").mkdirs()
        File(destCanonical, ".paradox_extracted").writeText("ok\n")
    }

    private fun applyFileMode(file: File, mode: Int) {
        file.setReadable(true, false)
        file.setWritable(true, true)
        if ((mode and 0x49) != 0) {
            file.setExecutable(true, false)
        }
    }

    private fun parsePaxRecords(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var idx = 0
        while (idx < text.length) {
            val sp = text.indexOf(' ', idx)
            if (sp <= idx) break
            val len = text.substring(idx, sp).toIntOrNull() ?: break
            val end = (idx + len).coerceAtMost(text.length)
            val record = text.substring(sp + 1, end).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) {
                out[record.substring(0, eq)] = record.substring(eq + 1)
            }
            idx = end
        }
        return out
    }

    private fun readTarString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = (offset + length).coerceAtMost(buf.size)
        while (end < limit && buf[end].toInt() != 0) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        val s = readTarString(buf, offset, length).trim()
        if (s.isEmpty()) return 0L
        return s.toLongOrNull(8) ?: 0L
    }

    private fun isAllZero(buf: ByteArray): Boolean = buf.all { it.toInt() == 0 }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val n = input.read(buf, total, len - total)
            if (n < 0) return total
            total += n
        }
        return total
    }

    private fun readExactBytes(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        val n = readFullyOrEof(input, out, len)
        if (n < len) throw EOFException("Unexpected EOF in tar stream")
        return out
    }

    private fun copyLimited(input: InputStream, out: OutputStream, size: Long) {
        val buf = ByteArray(32 * 1024)
        var left = size
        while (left > 0L) {
            val step = minOf(buf.size.toLong(), left).toInt()
            val n = input.read(buf, 0, step)
            if (n < 0) throw EOFException("Unexpected EOF in tar entry")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        val buf = ByteArray(8192)
        var left = bytes
        while (left > 0L) {
            val step = minOf(buf.size.toLong(), left).toInt()
            val n = input.read(buf, 0, step)
            if (n < 0) break
            left -= n
        }
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val rem = (size % 512L).toInt()
        if (rem != 0) {
            skipFully(input, (512 - rem).toLong())
        }
    }
}

/**
 * Manages guest ROM images:
 *  - Official Alpine Linux 3.21 ARM64 Mini Rootfs (Rootless — boots on unrooted ARM64 without root)
 *  - Official Waydroid ARM64 LineageOS 20.0 (Android 13) VANILLA & GAPPS + MAINLINE vendor (Rooted)
 *  - Local .tar.gz / .vrom / .zip / .img imports with format inspection and SHA-256 deduplication
 */
class VmRomManager(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder().followRedirects(true).build(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private val romsRoot = File(context.filesDir, "paradox_vm/roms").also { it.mkdirs() }
    private val localCatalogFile = File(romsRoot, "local_roms.json")

    private val _roms = MutableStateFlow<List<VmRomImage>>(loadLocalRoms())
    val roms: StateFlow<List<VmRomImage>> = _roms.asStateFlow()

    private val _downloads = MutableStateFlow<Map<String, RomDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, RomDownloadState>> = _downloads.asStateFlow()

    suspend fun refreshCatalog(): Result<List<VmRomImage>> = withContext(Dispatchers.IO) {
        runCatching {
            val remoteRoms = mutableListOf<VmRomImage>()

            // 1. Official Alpine Linux 3.21 ARM64 Mini Rootfs — Rootless Ready (~3.8 MB)
            val alpineYaml = fetchText(ALPINE_ARM64_RELEASES_YAML).getOrNull()
            val alpine = alpineYaml?.let { AlpineOtaParser.parseMiniRootfs(it, ALPINE_ARM64_BASE_URL) }
                ?: AlpineOtaParser.AlpineEntry(
                    version = DEFAULT_ALPINE_VERSION,
                    fileName = DEFAULT_ALPINE_FILE,
                    sha256 = DEFAULT_ALPINE_SHA256,
                    sizeBytes = DEFAULT_ALPINE_SIZE,
                    downloadUrl = "$ALPINE_ARM64_BASE_URL/$DEFAULT_ALPINE_FILE",
                )
            remoteRoms += buildAlpineRom(alpine)

            // 2. Official Waydroid ARM64 Android 13 OTA images (requires host root)
            val vendorRaw = fetchText(WAYDROID_ARM64_VENDOR_OTA).getOrNull()
            val vendor = vendorRaw?.let { WaydroidOtaParser.parseLatest(it) }

            val vanillaRaw = fetchText(WAYDROID_ARM64_VANILLA_OTA).getOrNull()
            val vanilla = vanillaRaw?.let { WaydroidOtaParser.parseLatest(it) }
            if (vanilla != null) {
                val romId = "waydroid-arm64-vanilla-${vanilla.version}"
                remoteRoms += buildWaydroidRom(
                    id = romId,
                    displayName = "Android 13 (LineageOS ${vanilla.version} Vanilla)",
                    variant = "Android Container · Requires Host Root",
                    system = vanilla,
                    vendor = vendor,
                )
            }

            val gappsRaw = fetchText(WAYDROID_ARM64_GAPPS_OTA).getOrNull()
            val gapps = gappsRaw?.let { WaydroidOtaParser.parseLatest(it) }
            if (gapps != null) {
                val romId = "waydroid-arm64-gapps-${gapps.version}"
                remoteRoms += buildWaydroidRom(
                    id = romId,
                    displayName = "Android 13 (LineageOS ${gapps.version} GApps)",
                    variant = "Android Container + Play Services · Requires Host Root",
                    system = gapps,
                    vendor = vendor,
                )
            }

            val merged = loadLocalRoms() + remoteRoms
            _roms.value = merged
            merged
        }
    }

    suspend fun downloadRom(rom: VmRomImage): Result<VmRomImage> =
        if (rom.format == RomFormat.LINUX_ROOTFS_TAR_GZ) {
            downloadRootlessTarball(rom)
        } else {
            downloadWaydroidRom(rom)
        }

    suspend fun downloadRootlessTarball(rom: VmRomImage): Result<VmRomImage> = withContext(Dispatchers.IO) {
        runCatching {
            require(rom.systemUrl.isNotBlank()) { "ROM has no download URL" }
            val romDir = File(romsRoot, rom.id).also { it.mkdirs() }
            val destTar = File(romDir, "rootfs.tar.gz")
            streamDownload(rom.id, "Downloading Alpine ARM64 rootfs…", rom.systemUrl, destTar, rom.systemSizeBytes)
            if (rom.systemSha256.isNotBlank()) {
                setProgress(rom.id, "Verifying SHA-256…", rom.systemSizeBytes, rom.systemSizeBytes)
                val actual = sha256File(destTar)
                if (!actual.equals(rom.systemSha256, ignoreCase = true)) {
                    destTar.delete()
                    error("SHA-256 mismatch (expected ${rom.systemSha256.take(12)}, got ${actual.take(12)})")
                }
            }
            val updated = rom.copy(
                localSystemPath = destTar.absolutePath,
                systemSizeBytes = destTar.length(),
            )
            updateRomInList(updated)
            clearProgress(rom.id)
            updated
        }.onFailure { err ->
            _downloads.value = _downloads.value + (
                rom.id to RomDownloadState(
                    romId = rom.id,
                    stage = "Failed",
                    bytesRead = 0L,
                    totalBytes = 0L,
                    inProgress = false,
                    error = err.message ?: "Download failed",
                )
            )
        }
    }

    suspend fun downloadWaydroidRom(rom: VmRomImage): Result<VmRomImage> = withContext(Dispatchers.IO) {
        runCatching {
            require(rom.systemUrl.isNotBlank()) { "ROM has no download URL" }
            val romDir = File(romsRoot, rom.id).also { it.mkdirs() }

            val sysZip = File(romDir, "system.zip")
            streamDownload(rom.id, "Downloading system.img…", rom.systemUrl, sysZip, rom.systemSizeBytes)
            if (rom.systemSha256.isNotBlank()) {
                setProgress(rom.id, "Verifying system SHA-256…", rom.systemSizeBytes, rom.systemSizeBytes)
                val actual = sha256File(sysZip)
                if (!actual.equals(rom.systemSha256, ignoreCase = true)) {
                    sysZip.delete()
                    error("System SHA-256 mismatch (expected ${rom.systemSha256.take(12)}, got ${actual.take(12)})")
                }
            }
            setProgress(rom.id, "Extracting system.img…", 0L, 1L)
            val sysImg = extractImageFromZip(sysZip, romDir, preferredName = "system.img")
                ?: error("No .img file found inside downloaded system archive")
            sysZip.delete()

            var vndImg: File? = null
            if (rom.vendorUrl.isNotBlank()) {
                val vndZip = File(romDir, "vendor.zip")
                streamDownload(rom.id, "Downloading vendor.img…", rom.vendorUrl, vndZip, rom.vendorSizeBytes)
                if (rom.vendorSha256.isNotBlank()) {
                    setProgress(rom.id, "Verifying vendor SHA-256…", rom.vendorSizeBytes, rom.vendorSizeBytes)
                    val actual = sha256File(vndZip)
                    if (!actual.equals(rom.vendorSha256, ignoreCase = true)) {
                        vndZip.delete()
                        error("Vendor SHA-256 mismatch")
                    }
                }
                setProgress(rom.id, "Extracting vendor.img…", 0L, 1L)
                vndImg = extractImageFromZip(vndZip, romDir, preferredName = "vendor.img")
                vndZip.delete()
            }

            val updated = rom.copy(
                localSystemPath = sysImg.absolutePath,
                localVendorPath = vndImg?.absolutePath,
            )
            updateRomInList(updated)
            clearProgress(rom.id)
            updated
        }.onFailure { err ->
            _downloads.value = _downloads.value + (
                rom.id to RomDownloadState(
                    romId = rom.id,
                    stage = "Failed",
                    bytesRead = 0L,
                    totalBytes = 0L,
                    inProgress = false,
                    error = err.message ?: "Download failed",
                )
            )
        }
    }

    /**
     * Imports a user-selected guest image from device storage with format inspection and
     * SHA-256 deduplication:
     *  - .tar.gz / .tgz (Rootless Linux minirootfs)
     *  - .vrom / .zip (Waydroid / VineOS archive with system.img / rootfs.img)
     *  - .img (raw ext4 / erofs / Android sparse image)
     *  - Detects Virtual Master proprietary XOR-encrypted ROMs and surfaces an explicit error.
     */
    suspend fun importLocalImage(uri: Uri): Result<VmRomImage> = withContext(Dispatchers.IO) {
        runCatching {
            val displayFilename = resolveDisplayName(uri) ?: "imported_rom.img"
            val id = "local-${UUID.randomUUID().toString().take(8)}"
            val romDir = File(romsRoot, id).also { it.mkdirs() }
            val lower = displayFilename.lowercase()
            val staged = File(romDir, "staged_import")

            try {
                copyUriToFile(uri, staged)
                val sha = sha256File(staged)
                val existingLocal = loadLocalRoms()
                val duplicate = existingLocal.firstOrNull {
                    it.systemSha256.equals(sha, ignoreCase = true) && it.isReady
                }
                if (duplicate != null) {
                    romDir.deleteRecursively()
                    return@runCatching duplicate
                }

                val inspected = RomInspector.inspectFile(staged, displayFilename)
                if (inspected.format == RomFormat.VIRTUAL_MASTER_PROPRIETARY) {
                    romDir.deleteRecursively()
                    error(inspected.note)
                }

                val sysImg: File
                var vndImg: File? = null
                var label = displayFilename.substringBeforeLast('.')
                var androidVer = if (inspected.format == RomFormat.LINUX_ROOTFS_TAR_GZ) "Linux" else "Custom"
                var apiLevel = if (inspected.format == RomFormat.LINUX_ROOTFS_TAR_GZ) 0 else 33

                if (inspected.format == RomFormat.LINUX_ROOTFS_TAR_GZ) {
                    sysImg = File(romDir, "rootfs.tar.gz")
                    staged.renameTo(sysImg)
                    label = displayFilename.removeSuffix(".tar.gz").removeSuffix(".tgz")
                } else if (lower.endsWith(".vrom") || lower.endsWith(".zip")) {
                    ZipFile(staged).use { zf ->
                        zf.getEntry("manifest.json")?.let { mEntry ->
                            val manifestText = zf.getInputStream(mEntry).bufferedReader().use { it.readText() }
                            runCatching {
                                val parsed = json.decodeFromString<VromManifest>(manifestText)
                                if (parsed.displayName.isNotBlank()) label = parsed.displayName
                                if (parsed.androidVersion.isNotBlank()) androidVer = parsed.androidVersion
                                if (parsed.apiLevel > 0) apiLevel = parsed.apiLevel
                            }
                        }
                    }
                    sysImg = extractImageFromZip(staged, romDir, preferredName = "system.img")
                        ?: error("Archive does not contain system.img or rootfs.img")
                    vndImg = extractNamedEntryFromZip(staged, romDir, "vendor.img")
                    staged.delete()
                } else {
                    sysImg = File(romDir, "system.img")
                    staged.renameTo(sysImg)
                }

                val variant = when (inspected.format) {
                    RomFormat.LINUX_ROOTFS_TAR_GZ -> "Rootless Linux · Works without Root"
                    RomFormat.ANDROID_IMAGE -> "Android Container · Requires Host Root"
                    else -> "Imported (${inspected.format.name})"
                }

                val rom = VmRomImage(
                    id = id,
                    displayName = label,
                    androidVersion = androidVer,
                    apiLevel = apiLevel,
                    variant = variant,
                    arch = "arm64-v8a",
                    format = inspected.format,
                    systemSha256 = sha,
                    systemSizeBytes = sysImg.length(),
                    vendorSizeBytes = vndImg?.length() ?: 0L,
                    localSystemPath = sysImg.absolutePath,
                    localVendorPath = vndImg?.absolutePath,
                    isLocalImport = true,
                    sourceLabel = "Local Import ($displayFilename)",
                    compatibilityNote = inspected.note,
                )

                val updatedLocal = existingLocal + rom
                saveLocalRoms(updatedLocal)
                _roms.value = updatedLocal + _roms.value.filterNot { it.isLocalImport }
                rom
            } catch (e: Throwable) {
                romDir.deleteRecursively()
                throw e
            }
        }
    }

    suspend fun deleteRomFiles(rom: VmRomImage) = withContext(Dispatchers.IO) {
        File(romsRoot, rom.id).deleteRecursively()
        if (rom.isLocalImport) {
            val updatedLocal = loadLocalRoms().filterNot { it.id == rom.id }
            saveLocalRoms(updatedLocal)
            _roms.value = _roms.value.filterNot { it.id == rom.id }
        } else {
            updateRomInList(rom.copy(localSystemPath = null, localVendorPath = null))
        }
    }

    /**
     * Exports a ROM image (downloading & verifying it first if not yet on device) to the user's
     * public Downloads/ParadoxVM folder via MediaStore.Downloads (API 29+) or public Downloads
     * directory (API 26-28). Streams in 64 KB chunks so large 1+ GB Android images never OOM.
     */
    suspend fun saveRomToDownloads(rom: VmRomImage): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val readyRom = if (rom.isReady) {
                rom
            } else {
                downloadRom(rom).getOrThrow()
            }
            val sysPath = readyRom.localSystemPath
                ?: error("ROM system image is not present on device.")
            val sysFile = File(sysPath)
            require(sysFile.exists() && sysFile.length() > 0L) {
                "ROM file missing at $sysPath"
            }

            val slug = readyRom.displayName
                .lowercase()
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-')
                .ifBlank { readyRom.id }

            val sysFileName = if (readyRom.format == RomFormat.LINUX_ROOTFS_TAR_GZ) {
                val fromUrl = readyRom.systemUrl.substringAfterLast('/')
                if (fromUrl.endsWith(".tar.gz") || fromUrl.endsWith(".tgz")) fromUrl else "$slug.tar.gz"
            } else {
                val ext = sysFile.extension.ifBlank { "img" }
                "$slug-system.$ext"
            }
            val sysMime = if (sysFileName.endsWith(".gz") || sysFileName.endsWith(".tgz")) {
                "application/gzip"
            } else {
                "application/octet-stream"
            }

            val vendorFile = readyRom.localVendorPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
            val totalBytes = sysFile.length() + (vendorFile?.length() ?: 0L)
            var copiedTotal = 0L

            try {
                setProgress(readyRom.id, "Saving to Downloads/ParadoxVM…", 0L, totalBytes)
                exportFileToDownloads(sysFile, sysFileName, sysMime) { delta ->
                    copiedTotal += delta
                    setProgress(readyRom.id, "Saving $sysFileName…", copiedTotal, totalBytes)
                }

                val savedNames = mutableListOf(sysFileName)
                if (vendorFile != null) {
                    val vndExt = vendorFile.extension.ifBlank { "img" }
                    val vndFileName = "$slug-vendor.$vndExt"
                    exportFileToDownloads(vendorFile, vndFileName, "application/octet-stream") { delta ->
                        copiedTotal += delta
                        setProgress(readyRom.id, "Saving $vndFileName…", copiedTotal, totalBytes)
                    }
                    savedNames += vndFileName
                }

                clearProgress(readyRom.id)
                "Saved to Downloads/ParadoxVM/${savedNames.joinToString(" & ")}"
            } catch (e: Throwable) {
                _downloads.value = _downloads.value + (
                    readyRom.id to RomDownloadState(
                        romId = readyRom.id,
                        stage = "Save failed",
                        bytesRead = copiedTotal,
                        totalBytes = totalBytes,
                        inProgress = false,
                        error = e.message ?: e.javaClass.simpleName,
                    )
                )
                throw e
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun exportFileToDownloads(
        source: File,
        displayName: String,
        mimeType: String,
        onChunkCopied: (Long) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ParadoxVM")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Failed to create Downloads entry for $displayName")
            try {
                resolver.openOutputStream(uri, "w")?.use { out ->
                    streamCopyWithProgress(source, out, onChunkCopied)
                } ?: error("Failed to open Downloads output stream for $displayName")
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ParadoxVM",
            )
            if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
                error("Cannot create ${downloadsDir.absolutePath} (storage permission required on Android 8–9)")
            }
            val dest = File(downloadsDir, displayName)
            dest.outputStream().buffered(BUFFER_SIZE).use { out ->
                streamCopyWithProgress(source, out, onChunkCopied)
            }
        }
    }

    private fun streamCopyWithProgress(
        source: File,
        output: OutputStream,
        onChunkCopied: (Long) -> Unit,
    ) {
        source.inputStream().buffered(BUFFER_SIZE).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            var lastNotify = 0L
            var pending = 0L
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                output.write(buf, 0, n)
                pending += n
                val now = System.currentTimeMillis()
                if (now - lastNotify >= 150L) {
                    onChunkCopied(pending)
                    pending = 0L
                    lastNotify = now
                }
            }
            if (pending > 0L) onChunkCopied(pending)
            output.flush()
        }
    }

    private fun buildAlpineRom(entry: AlpineOtaParser.AlpineEntry): VmRomImage {
        val id = "alpine-arm64-${entry.version}"
        val dir = File(romsRoot, id)
        val tarFile = File(dir, "rootfs.tar.gz").takeIf { it.exists() && it.length() > 0L }
        return VmRomImage(
            id = id,
            displayName = "Alpine Linux ${entry.version} ARM64 (Rootless)",
            androidVersion = "Linux",
            apiLevel = 0,
            variant = "Rootless Ready · Works without Root (~4 MB)",
            arch = "arm64-v8a",
            format = RomFormat.LINUX_ROOTFS_TAR_GZ,
            systemUrl = entry.downloadUrl,
            systemSha256 = entry.sha256,
            systemSizeBytes = entry.sizeBytes,
            localSystemPath = tarFile?.absolutePath,
            isLocalImport = false,
            sourceLabel = "Alpine Linux Official CDN",
            compatibilityNote = "Boots genuinely on unrooted ARM64 Android 10–15 via ptrace + W^X-safe ELF64 loader with toggleable Guest Root (uid=0) & apk package manager.",
        )
    }

    private fun buildWaydroidRom(
        id: String,
        displayName: String,
        variant: String,
        system: WaydroidOtaParser.OtaEntry,
        vendor: WaydroidOtaParser.OtaEntry?,
    ): VmRomImage {
        val dir = File(romsRoot, id)
        val sysFile = File(dir, "system.img").takeIf { it.exists() && it.length() > 0L }
        val vndFile = File(dir, "vendor.img").takeIf { it.exists() && it.length() > 0L }
        return VmRomImage(
            id = id,
            displayName = displayName,
            androidVersion = "13",
            apiLevel = 33,
            variant = variant,
            arch = "arm64-v8a",
            format = RomFormat.ANDROID_IMAGE,
            systemUrl = system.url,
            systemSha256 = system.id,
            systemSizeBytes = system.size,
            vendorUrl = vendor?.url.orEmpty(),
            vendorSha256 = vendor?.id.orEmpty(),
            vendorSizeBytes = vendor?.size ?: 0L,
            localSystemPath = sysFile?.absolutePath,
            localVendorPath = vndFile?.absolutePath,
            isLocalImport = false,
            sourceLabel = "Waydroid OTA (ARM64)",
            compatibilityNote = "Full Android 13 container image. Requires host root (uid 0) with kernel unshare/loop/mount support.",
        )
    }

    private fun fetchText(url: String): Result<String> = runCatching {
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body.string()
        }
    }

    private fun streamDownload(romId: String, stage: String, url: String, dest: File, expectedBytes: Long) {
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} downloading $url")
            val body = resp.body
            val total = body.contentLength().takeIf { it > 0L } ?: expectedBytes
            var readTotal = 0L
            var lastEmit = 0L
            dest.outputStream().buffered(BUFFER_SIZE).use { out ->
                body.byteStream().buffered(BUFFER_SIZE).use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                        readTotal += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 200L) {
                            lastEmit = now
                            setProgress(romId, stage, readTotal, total)
                        }
                    }
                }
            }
            setProgress(romId, stage, readTotal, total)
        }
    }

    private fun extractImageFromZip(zipFile: File, destDir: File, preferredName: String): File? {
        ZipFile(zipFile).use { zf ->
            val entries = zf.entries().toList().filterNot { it.isDirectory }
            val chosen = entries.firstOrNull { it.name.endsWith("system.img", ignoreCase = true) }
                ?: entries.firstOrNull { it.name.endsWith("rootfs.img", ignoreCase = true) }
                ?: entries.firstOrNull { it.name.endsWith(preferredName, ignoreCase = true) }
                ?: entries.firstOrNull { it.name.endsWith(".img", ignoreCase = true) }
                ?: return null
            val out = File(destDir, preferredName)
            zf.getInputStream(chosen).buffered(BUFFER_SIZE).use { input ->
                out.outputStream().buffered(BUFFER_SIZE).use { output ->
                    input.copyTo(output, BUFFER_SIZE)
                }
            }
            return out
        }
    }

    private fun extractNamedEntryFromZip(zipFile: File, destDir: File, fileName: String): File? {
        ZipFile(zipFile).use { zf ->
            val entry = zf.entries().toList()
                .firstOrNull { !it.isDirectory && it.name.endsWith(fileName, ignoreCase = true) }
                ?: return null
            val out = File(destDir, fileName)
            zf.getInputStream(entry).buffered(BUFFER_SIZE).use { input ->
                out.outputStream().buffered(BUFFER_SIZE).use { output ->
                    input.copyTo(output, BUFFER_SIZE)
                }
            }
            return out
        }
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().buffered(BUFFER_SIZE).use { output ->
                input.copyTo(output, BUFFER_SIZE)
            }
        } ?: error("Unable to open selected file URI")
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(BUFFER_SIZE).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            var n: Int
            while (input.read(buf).also { n = it } != -1) digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun setProgress(romId: String, stage: String, read: Long, total: Long) {
        _downloads.value = _downloads.value + (
            romId to RomDownloadState(
                romId = romId,
                stage = stage,
                bytesRead = read,
                totalBytes = total,
                inProgress = true,
            )
        )
    }

    private fun clearProgress(romId: String) {
        _downloads.value = _downloads.value - romId
    }

    private fun updateRomInList(updated: VmRomImage) {
        _roms.value = _roms.value.map { if (it.id == updated.id) updated else it }
    }

    private fun loadLocalRoms(): List<VmRomImage> {
        if (!localCatalogFile.exists()) return emptyList()
        return runCatching {
            val loaded = json.decodeFromString<List<VmRomImage>>(localCatalogFile.readText())
                .filter { rom -> rom.localSystemPath?.let { File(it).exists() } == true }
            // Re-inspect previously imported local ROMs so legacy Virtual Master imports are flagged clearly
            loaded.map { rom ->
                val path = rom.localSystemPath
                if (rom.compatibilityNote.isBlank() && path != null) {
                    val fileName = rom.sourceLabel
                        .substringAfter('(', "")
                        .substringBefore(')', "")
                        .ifBlank { rom.displayName }
                    val inspected = RomInspector.inspectFile(File(path), fileName)
                    rom.copy(format = inspected.format, compatibilityNote = inspected.note)
                } else {
                    rom
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveLocalRoms(list: List<VmRomImage>) {
        runCatching { localCatalogFile.writeText(json.encodeToString(list)) }
    }

    @Serializable
    private data class VromManifest(
        val displayName: String = "",
        val androidVersion: String = "",
        val apiLevel: Int = 0,
    )

    companion object {
        const val ALPINE_ARM64_BASE_URL = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64"
        const val ALPINE_ARM64_RELEASES_YAML = "$ALPINE_ARM64_BASE_URL/latest-releases.yaml"
        const val DEFAULT_ALPINE_VERSION = "3.21.10"
        const val DEFAULT_ALPINE_FILE = "alpine-minirootfs-3.21.10-aarch64.tar.gz"
        const val DEFAULT_ALPINE_SHA256 = "fc957a820e80660eec7c1dde2b619385f153f1c04d0eb537449eb6b6c24ba107"
        const val DEFAULT_ALPINE_SIZE = 3831092L

        const val WAYDROID_ARM64_VANILLA_OTA = "https://ota.waydro.id/system/lineage/waydroid_arm64/VANILLA.json"
        const val WAYDROID_ARM64_GAPPS_OTA = "https://ota.waydro.id/system/lineage/waydroid_arm64/GAPPS.json"
        const val WAYDROID_ARM64_VENDOR_OTA = "https://ota.waydro.id/vendor/waydroid_arm64/MAINLINE.json"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
