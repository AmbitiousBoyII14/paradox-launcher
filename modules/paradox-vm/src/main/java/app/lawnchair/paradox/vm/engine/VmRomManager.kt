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
import android.net.Uri
import android.provider.OpenableColumns
import app.lawnchair.paradox.vm.model.RomDownloadState
import app.lawnchair.paradox.vm.model.VmRomImage
import java.io.File
import java.security.MessageDigest
import java.util.UUID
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

/**
 * Manages real Android guest ROM images:
 *  - Fetches official Waydroid ARM64 LineageOS 20.0 (Android 13) VANILLA & GAPPS + MAINLINE vendor OTA manifests
 *  - Streams downloads with OkHttp, verifies SHA-256 checksums, and extracts system.img / vendor.img
 *  - Imports local .vrom (VineOS zip), Waydroid .zip, or raw/sparse .img files from device storage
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
            val vendorRaw = fetchText(WAYDROID_ARM64_VENDOR_OTA).getOrNull()
            val vendor = vendorRaw?.let { WaydroidOtaParser.parseLatest(it) }

            val remoteRoms = mutableListOf<VmRomImage>()

            val vanillaRaw = fetchText(WAYDROID_ARM64_VANILLA_OTA).getOrNull()
            val vanilla = vanillaRaw?.let { WaydroidOtaParser.parseLatest(it) }
            if (vanilla != null) {
                val romId = "waydroid-arm64-vanilla-${vanilla.version}"
                remoteRoms += buildWaydroidRom(
                    id = romId,
                    displayName = "Android 13 (LineageOS ${vanilla.version} Vanilla)",
                    variant = "VANILLA (Lighter — Best for 4 GB RAM)",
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
                    variant = "GAPPS (Includes Play Services)",
                    system = gapps,
                    vendor = vendor,
                )
            }

            val merged = loadLocalRoms() + remoteRoms
            _roms.value = merged
            merged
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
     * Imports a user-selected Android guest image from device storage:
     *  - .vrom (VineOS archive containing rootfs.img / system.img + optional manifest.json)
     *  - .zip (Waydroid system/vendor archive containing system.img / vendor.img)
     *  - .img (raw or Android sparse ext4/erofs/squashfs system/rootfs image)
     */
    suspend fun importLocalImage(uri: Uri): Result<VmRomImage> = withContext(Dispatchers.IO) {
        runCatching {
            val displayFilename = resolveDisplayName(uri) ?: "imported_rom.img"
            val id = "local-${UUID.randomUUID().toString().take(8)}"
            val romDir = File(romsRoot, id).also { it.mkdirs() }
            val lower = displayFilename.lowercase()

            val sysImg: File
            var vndImg: File? = null
            var label = displayFilename.substringBeforeLast('.')
            var androidVer = "Custom"
            var apiLevel = 33

            if (lower.endsWith(".vrom") || lower.endsWith(".zip")) {
                val tmpZip = File(romDir, "import.zip")
                copyUriToFile(uri, tmpZip)
                ZipFile(tmpZip).use { zf ->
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
                sysImg = extractImageFromZip(tmpZip, romDir, preferredName = "system.img")
                    ?: error("Archive does not contain system.img or rootfs.img")
                vndImg = extractNamedEntryFromZip(tmpZip, romDir, "vendor.img")
                tmpZip.delete()
            } else {
                sysImg = File(romDir, "system.img")
                copyUriToFile(uri, sysImg)
            }

            val rom = VmRomImage(
                id = id,
                displayName = label,
                androidVersion = androidVer,
                apiLevel = apiLevel,
                variant = "Imported",
                arch = "arm64-v8a",
                systemSizeBytes = sysImg.length(),
                vendorSizeBytes = vndImg?.length() ?: 0L,
                localSystemPath = sysImg.absolutePath,
                localVendorPath = vndImg?.absolutePath,
                isLocalImport = true,
                sourceLabel = "Local Import ($displayFilename)",
            )

            val updatedLocal = loadLocalRoms() + rom
            saveLocalRoms(updatedLocal)
            _roms.value = updatedLocal + _roms.value.filterNot { it.isLocalImport }
            rom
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
            json.decodeFromString<List<VmRomImage>>(localCatalogFile.readText())
                .filter { rom -> rom.localSystemPath?.let { File(it).exists() } == true }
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
        const val WAYDROID_ARM64_VANILLA_OTA = "https://ota.waydro.id/system/lineage/waydroid_arm64/VANILLA.json"
        const val WAYDROID_ARM64_GAPPS_OTA = "https://ota.waydro.id/system/lineage/waydroid_arm64/GAPPS.json"
        const val WAYDROID_ARM64_VENDOR_OTA = "https://ota.waydro.id/vendor/waydroid_arm64/MAINLINE.json"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
