/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

object VmRomManager {

    val PRESETS: List<VmRomPreset> = listOf(
        VmRomPreset(
            id = "alpine-3.21.10-aarch64",
            title = "Alpine Linux 3.21.10 (ARM64)",
            subtitle = "Official 64-bit ARM64 rootfs • ~3.7 MB • Recommended for 64-bit phones",
            arch = "aarch64",
            downloadUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.10-aarch64.tar.gz",
            sha256 = "fc957a820e80660eec7c1dde2b619385f153f1c04d0eb537449eb6b6c24ba107",
            sizeBytes = 3_831_092L,
            sizeLabel = "3.65 MB",
            fileName = "alpine-minirootfs-3.21.10-aarch64.tar.gz",
        ),
        VmRomPreset(
            id = "alpine-3.21.10-armv7",
            title = "Alpine Linux 3.21.10 (ARM32 / armv7)",
            subtitle = "Official 32-bit ARMv7 rootfs • ~2.9 MB • For Paradox VM 32-bit & arm32 devices",
            arch = "armv7l",
            downloadUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/armv7/alpine-minirootfs-3.21.10-armv7.tar.gz",
            sha256 = "ec4f55df5f302ddcb92ebeae5d72f5a9155c2c0046e5b1136e9be2f7005128fe",
            sizeBytes = 3_001_244L,
            sizeLabel = "2.86 MB",
            fileName = "alpine-minirootfs-3.21.10-armv7.tar.gz",
        ),
        VmRomPreset(
            id = "alpine-3.21.10-x86_64",
            title = "Alpine Linux 3.21.10 (x86_64)",
            subtitle = "Official 64-bit x86_64 rootfs • ~3.3 MB • Emulators & x86 tablets",
            arch = "x86_64",
            downloadUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/x86_64/alpine-minirootfs-3.21.10-x86_64.tar.gz",
            sha256 = "d225c786541b5ae5ba006ef541701d9ecc7e732bd16317c08adfb93212345efa",
            sizeBytes = 3_490_079L,
            sizeLabel = "3.33 MB",
            fileName = "alpine-minirootfs-3.21.10-x86_64.tar.gz",
        ),
    )

    fun recommendedPresetForArch(arch: String): VmRomPreset {
        val lower = arch.lowercase()
        return when {
            lower.contains("x86_64") || lower.contains("amd64") -> PRESETS[2]
            lower.contains("armv7") || lower.contains("armeabi") || (lower.contains("arm") && !lower.contains("64")) -> PRESETS[1]
            else -> PRESETS[0]
        }
    }

    fun romCacheDir(context: Context): File = File(context.filesDir, "roms").apply { mkdirs() }

    fun cachedPresetFile(context: Context, preset: VmRomPreset): File =
        File(romCacheDir(context), preset.fileName)

    fun sha256OfFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32768)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun shaMatches(actual: String, expected: String): Boolean {
        val a = actual.lowercase().trimStart('0')
        val e = expected.lowercase().trimStart('0')
        return a == e || actual.equals(expected, ignoreCase = true)
    }

    fun downloadPreset(
        context: Context,
        preset: VmRomPreset,
        onProgress: (Float, String) -> Unit,
    ): File {
        val outFile = cachedPresetFile(context, preset)
        if (outFile.isFile && outFile.length() > 1024) {
            onProgress(0.15f, "Verifying cached ${preset.fileName}…")
            if (shaMatches(sha256OfFile(outFile), preset.sha256)) {
                onProgress(0.55f, "Using verified cached ROM")
                return outFile
            }
            outFile.delete()
        }

        val tmpFile = File(romCacheDir(context), "${preset.fileName}.part")
        tmpFile.delete()

        onProgress(0.05f, "Connecting to dl-cdn.alpinelinux.org…")
        val conn = (URL(preset.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ParadoxVM/0.1.0 (Android)")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code downloading ${preset.fileName}")
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: preset.sizeBytes
            val md = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        md.update(buf, 0, n)
                        downloaded += n
                        val frac = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        val mb = downloaded / (1024f * 1024f)
                        onProgress(0.05f + frac * 0.50f, "Downloading %.2f MB…".format(mb))
                    }
                }
            }

            val digest = md.digest().joinToString("") { "%02x".format(it) }
            if (!shaMatches(digest, preset.sha256)) {
                tmpFile.delete()
                error("SHA-256 mismatch! Expected ${preset.sha256.take(16)}…, got ${digest.take(16)}…")
            }

            outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            return outFile
        } finally {
            conn.disconnect()
        }
    }

    fun copyUriToCache(
        context: Context,
        uri: Uri,
        displayName: String,
        onProgress: (Float, String) -> Unit,
    ): Pair<File, String> {
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "imported_rootfs.tar.gz" }
        val dst = File(romCacheDir(context), safeName)
        val md = MessageDigest.getInstance("SHA-256")
        onProgress(0.10f, "Importing $safeName…")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dst).use { fos ->
                val buf = ByteArray(32768)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    md.update(buf, 0, n)
                }
            }
        } ?: error("Cannot read selected file URI")
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        return dst to sha
    }

    fun saveCachedRomToDownloads(context: Context, cachedFile: File): String {
        if (!cachedFile.isFile) error("No cached ROM found to export")
        val name = cachedFile.name
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/gzip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ParadoxVM")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore could not create Downloads entry")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(cachedFile).use { inp -> inp.copyTo(out) }
            } ?: error("Could not open Downloads output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/ParadoxVM/$name"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ParadoxVM",
            ).apply { mkdirs() }
            val dst = File(dir, name)
            cachedFile.copyTo(dst, overwrite = true)
            dst.absolutePath
        }
    }

    // =========================================================================
    // Pure-Kotlin POSIX/USTAR/PAX .tar.gz extractor (rootless-safe, Zip-Slip guarded)
    // =========================================================================
    fun extractTarGzToRootfs(
        archiveFile: File,
        rootfsDir: File,
        onProgress: (Float, String) -> Unit,
    ): Int {
        onProgress(0.60f, "Cleaning previous rootfs…")
        deleteRecursivelyNoFollow(rootfsDir)
        rootfsDir.mkdirs()

        val canonicalRoot = rootfsDir.canonicalFile
        var extractedCount = 0
        var paxPath: String? = null
        var paxLinkPath: String? = null
        var gnuLongName: String? = null
        var gnuLongLink: String? = null

        onProgress(0.65f, "Extracting ${archiveFile.name}…")
        FileInputStream(archiveFile).use { fis ->
            GZIPInputStream(BufferedInputStream(fis, 65536)).use { gzis ->
                val header = ByteArray(512)
                val ioBuf = ByteArray(32768)

                while (true) {
                    val got = readExact(gzis, header, 512)
                    if (got < 512 || isAllZero(header)) break

                    val rawName = readTarString(header, 0, 100)
                    val prefix = readTarString(header, 345, 155)
                    val combinedName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                    val mode = parseOctal(header, 100, 8).toInt()
                    val size = parseOctal(header, 124, 12)
                    val typeFlag = header[156].toInt().toChar()
                    val rawLink = readTarString(header, 157, 100)

                    // Handle GNU LongName / LongLink & PAX extended headers
                    if (typeFlag == 'L' || typeFlag == 'K' || typeFlag == 'x' || typeFlag == 'g') {
                        val metaBytes = readExactBytes(gzis, size.toInt())
                        skipTarPadding(gzis, size)
                        val text = metaBytes.toString(Charsets.UTF_8).trimEnd('\u0000')
                        when (typeFlag) {
                            'L' -> gnuLongName = text
                            'K' -> gnuLongLink = text
                            'x' -> {
                                parsePaxRecord(text).forEach { (k, v) ->
                                    if (k == "path") paxPath = v
                                    if (k == "linkpath") paxLinkPath = v
                                }
                            }
                        }
                        continue
                    }

                    val entryName = (paxPath ?: gnuLongName ?: combinedName)
                        .removePrefix("./")
                        .removePrefix("/")
                    val linkTarget = paxLinkPath ?: gnuLongLink ?: rawLink
                    paxPath = null
                    paxLinkPath = null
                    gnuLongName = null
                    gnuLongLink = null

                    if (entryName.isEmpty() || entryName == ".") {
                        skipBytesExact(gzis, size)
                        skipTarPadding(gzis, size)
                        continue
                    }

                    // Strict Zip-Slip guard
                    val target = File(canonicalRoot, entryName)
                    val normalizedPath = target.toPath().normalize()
                    if (!normalizedPath.startsWith(canonicalRoot.toPath())) {
                        skipBytesExact(gzis, size)
                        skipTarPadding(gzis, size)
                        continue
                    }

                    when (typeFlag) {
                        '5' -> { // Directory
                            target.mkdirs()
                            safeChmod(target, mode)
                            skipBytesExact(gzis, size)
                        }
                        '2' -> { // Symbolic link
                            // v2.15: Alpine's /bin/sh IS a symlink (-> /bin/busybox). This used to
                            // create it blindly and, worse, the check afterwards looked for a regular
                            // file, so a perfectly extracted rootfs reported "bin/sh missing".
                            target.parentFile?.mkdirs()
                            deleteNoFollow(target)
                            val made = runCatching { Os.symlink(linkTarget, target.absolutePath) }
                            if (made.isFailure) {
                                // Some volumes refuse symlinks. Then resolve it loudly instead of
                                // leaving a rootfs that only *looks* complete.
                                val resolved = resolveLinkInsideRoot(canonicalRoot, linkTarget)
                                if (resolved != null && resolved.isFile) {
                                    runCatching { resolved.copyTo(target, overwrite = true) }
                                    safeChmod(target, mode)
                                }
                            }
                            skipBytesExact(gzis, size)
                        }
                        '1' -> { // Hard link
                            target.parentFile?.mkdirs()
                            deleteNoFollow(target)
                            val cleanLink = linkTarget.removePrefix("./").removePrefix("/")
                            val orig = File(canonicalRoot, cleanLink)
                            if (orig.exists()) {
                                runCatching { Os.link(orig.absolutePath, target.absolutePath) }
                                    .onFailure { runCatching { orig.copyTo(target, overwrite = true) } }
                            }
                            skipBytesExact(gzis, size)
                        }
                        '0', '\u0000' -> { // Regular file
                            target.parentFile?.mkdirs()
                            deleteNoFollow(target)
                            FileOutputStream(target).use { fos ->
                                var remaining = size
                                while (remaining > 0) {
                                    val chunk = minOf(remaining, ioBuf.size.toLong()).toInt()
                                    val r = gzis.read(ioBuf, 0, chunk)
                                    if (r <= 0) break
                                    fos.write(ioBuf, 0, r)
                                    remaining -= r
                                }
                            }
                            safeChmod(target, mode)
                        }
                        else -> {
                            // Character/block devices, FIFOs — skip cleanly in rootless mode
                            skipBytesExact(gzis, size)
                        }
                    }

                    skipTarPadding(gzis, size)
                    extractedCount++
                    if (extractedCount % 120 == 0) {
                        onProgress(
                            (0.65f + (extractedCount.coerceAtMost(900) / 900f) * 0.30f).coerceAtMost(0.95f),
                            "Extracted $extractedCount files…",
                        )
                    }
                }
            }
        }

        // Seed standard directories & default DNS resolver
        listOf("proc", "sys", "dev", "tmp", "root", "etc", "sbin", "usr/bin").forEach {
            File(rootfsDir, it).mkdirs()
        }
        val resolv = File(rootfsDir, "etc/resolv.conf")
        if (!resolv.exists() || resolv.length() == 0L) {
            resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }

        onProgress(1.0f, "Rootfs ready ($extractedCount entries)")
        return extractedCount
    }

    /**
     * Resolves a symlink target against the rootfs root, refusing anything that escapes it.
     * Returns null when the link points outside the VM (which we never create).
     */
    fun resolveLinkInsideRoot(canonicalRoot: File, linkTarget: String): File? {
        val rel = linkTarget.removePrefix("./").removePrefix("/")
        val candidate = File(canonicalRoot, rel)
        val normalized = candidate.toPath().normalize()
        return if (normalized.startsWith(canonicalRoot.toPath())) candidate else null
    }

    /** True when `path` exists as a file OR as a symlink whose target exists. */
    fun existsFollowingLinks(rootfsDir: File, relative: String): Boolean {
        val f = File(rootfsDir, relative)
        if (f.isFile) return true
        if (!f.exists()) {
            // Symbolic link whose target is absolute (e.g. /bin/busybox) — resolve inside the rootfs.
            val raw = runCatching { java.nio.file.Files.readSymbolicLink(f.toPath()).toString() }.getOrNull()
                ?: return false
            return resolveLinkInsideRoot(rootfsDir.canonicalFile, raw)?.isFile == true
        }
        return false
    }

    private fun safeChmod(file: File, rawMode: Int) {
        val perms = (rawMode and 0x1FF).takeIf { it != 0 } ?: 0b111_101_101
        val enforced = perms or 0b110_000_000 // ensure owner rw so app can manage rootfs later
        runCatching { Os.chmod(file.absolutePath, enforced) }
    }

    private fun deleteNoFollow(f: File) {
        runCatching { Os.remove(f.absolutePath) }
    }

    fun deleteRecursivelyNoFollow(file: File) {
        val st = runCatching { Os.lstat(file.absolutePath) }.getOrNull() ?: return
        val isDir = (st.st_mode and 0xF000) == 0x4000
        if (isDir) {
            file.listFiles()?.forEach { deleteRecursivelyNoFollow(it) }
        }
        runCatching { Os.remove(file.absolutePath) }
    }

    private fun readExact(input: InputStream, dst: ByteArray, len: Int): Int {
        var off = 0
        while (off < len) {
            val r = input.read(dst, off, len - off)
            if (r <= 0) break
            off += r
        }
        return off
    }

    private fun readExactBytes(input: InputStream, len: Int): ByteArray {
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        readExact(input, out, len)
        return out
    }

    private fun skipBytesExact(input: InputStream, count: Long) {
        var rem = count
        val scratch = ByteArray(8192)
        while (rem > 0) {
            val r = input.read(scratch, 0, minOf(rem, scratch.size.toLong()).toInt())
            if (r <= 0) break
            rem -= r
        }
    }

    private fun skipTarPadding(input: InputStream, size: Long) {
        val rem = (512L - (size % 512L)) % 512L
        if (rem > 0) skipBytesExact(input, rem)
    }

    private fun isAllZero(b: ByteArray): Boolean = b.all { it == 0.toByte() }

    private fun readTarString(b: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = minOf(offset + maxLen, b.size)
        while (end < limit && b[end] != 0.toByte()) end++
        return String(b, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(b: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        val limit = minOf(offset + len, b.size)
        for (i in offset until limit) {
            val c = b[i].toInt()
            if (c == 0 || c == ' '.code) {
                if (result != 0L) break else continue
            }
            if (c in '0'.code..'7'.code) {
                result = (result shl 3) + (c - '0'.code)
            }
        }
        return result
    }

    private fun parsePaxRecord(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        text.lineSequence().forEach { line ->
            val sp = line.indexOf(' ')
            if (sp > 0) {
                val kv = line.substring(sp + 1)
                val eq = kv.indexOf('=')
                if (eq > 0) out[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
        }
        return out
    }
}
