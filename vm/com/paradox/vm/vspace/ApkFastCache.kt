/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * High-speed O(1) APK signature & split-APK metadata cache for big APKs (50 MB – 2 GB+).
 *
 * Eliminates the multi-second synchronous SHA-256 full-file verification performed by
 * PackageManager.getPackageArchiveInfo(GET_SIGNING_CERTIFICATES) on every launch by:
 *  1. Seeking directly to the APK Signing Block (v2 / v3) right before the ZIP EoCD (< 2 ms).
 *  2. Caching extracted X.509 DER certificate bytes & split classifications on disk per package.
 */
object ApkFastCache {
    private const val SIG_CACHE_MAGIC = 0x50585331 // "PXS1"
    private const val SPLIT_CACHE_MAGIC = 0x50585031 // "PXP1"
    private const val APK_SIG_BLOCK_MAGIC_LO = 0x20676953204b5041L // "APK Sig "
    private const val APK_SIG_BLOCK_MAGIC_HI = 0x3234206b636f6c42L // "Block 42"
    private const val APK_SIGNATURE_SCHEME_V2_ID = 0x7109871a
    private const val APK_SIGNATURE_SCHEME_V3_ID = 0xf05368c0.toInt()
    private const val MAX_SIG_BLOCK_BYTES = 2 * 1024 * 1024 // 2 MB cap

    data class SplitIndex(
        val dexSplits: List<String>,
        val libSplits: List<String>,
        val resSplits: List<String>,
        val allSplits: List<String>,
        val splitNames: List<String>,
    )

    /**
     * Reads cached X.509 DER signing certificates for [apkFile], or extracts them directly
     * from the APK Signing Block v2/v3 in < 2 ms without hashing the APK payload.
     */
    fun readOrBuildSigCache(pkgDir: File, apkFile: File): List<ByteArray> {
        val cacheFile = File(pkgDir, "sig_cache.v1")
        val apkSize = apkFile.length()
        val apkMtime = apkFile.lastModified()

        readSigCacheFile(cacheFile, apkSize, apkMtime)?.let { return it }

        val certs = runCatching { extractV2V3CertDerFast(apkFile) }.getOrDefault(emptyList())
        if (certs.isNotEmpty()) {
            runCatching { writeSigCacheFile(cacheFile, apkSize, apkMtime, certs) }
        }
        return certs
    }

    fun writeSigCacheFile(cacheFile: File, apkSize: Long, apkMtime: Long, certs: List<ByteArray>) {
        cacheFile.parentFile?.mkdirs()
        DataOutputStream(cacheFile.outputStream().buffered()).use { out ->
            out.writeInt(SIG_CACHE_MAGIC)
            out.writeLong(apkSize)
            out.writeLong(apkMtime)
            out.writeInt(certs.size)
            for (c in certs) {
                out.writeInt(c.size)
                out.write(c)
            }
        }
    }

    private fun readSigCacheFile(cacheFile: File, expectedSize: Long, expectedMtime: Long): List<ByteArray>? {
        if (!cacheFile.isFile) return null
        return runCatching {
            DataInputStream(cacheFile.inputStream().buffered()).use { inp ->
                if (inp.readInt() != SIG_CACHE_MAGIC) return null
                if (inp.readLong() != expectedSize) return null
                if (inp.readLong() != expectedMtime) return null
                val count = inp.readInt()
                if (count <= 0 || count > 16) return null
                val out = ArrayList<ByteArray>(count)
                repeat(count) {
                    val len = inp.readInt()
                    if (len <= 0 || len > 128 * 1024) return null
                    val buf = ByteArray(len)
                    inp.readFully(buf)
                    out += buf
                }
                out
            }
        }.getOrNull()
    }

    /**
     * Extracts X.509 DER certificates directly from an APK's v2/v3 APK Signing Block in O(1) time.
     * Never hashes or reads the APK body.
     */
    fun extractV2V3CertDerFast(apkFile: File): List<ByteArray> {
        if (!apkFile.isFile || apkFile.length() < 64) return emptyList()
        RandomAccessFile(apkFile, "r").use { raf ->
            val fileLen = raf.length()
            // 1. Locate ZIP End of Central Directory (EoCD) in the last <= 65558 bytes
            val tailLen = minOf(fileLen, 65558L).toInt()
            val tailOffset = fileLen - tailLen
            val tail = ByteArray(tailLen)
            raf.seek(tailOffset)
            raf.readFully(tail)

            var eocdIdx = -1
            for (i in (tailLen - 22) downTo 0) {
                if (tail[i] == 0x50.toByte() &&
                    tail[i + 1] == 0x4b.toByte() &&
                    tail[i + 2] == 0x05.toByte() &&
                    tail[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = (tail[i + 20].toInt() and 0xFF) or ((tail[i + 21].toInt() and 0xFF) shl 8)
                    if (i + 22 + commentLen == tailLen) {
                        eocdIdx = i
                        break
                    }
                }
            }
            if (eocdIdx < 0) return emptyList()

            val eocdBuf = ByteBuffer.wrap(tail, eocdIdx, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
            if (cdOffset < 32 || cdOffset > fileLen) return emptyList()

            // 2. Check the 24-byte APK Signing Block footer immediately before Central Directory
            val footer = ByteArray(24)
            raf.seek(cdOffset - 24)
            raf.readFully(footer)
            val footerBuf = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN)
            val sizeOfBlock = footerBuf.getLong(0)
            val magicLo = footerBuf.getLong(8)
            val magicHi = footerBuf.getLong(16)
            if (magicLo != APK_SIG_BLOCK_MAGIC_LO || magicHi != APK_SIG_BLOCK_MAGIC_HI) {
                return emptyList()
            }
            if (sizeOfBlock < 24 || sizeOfBlock > MAX_SIG_BLOCK_BYTES) return emptyList()

            val totalSize = sizeOfBlock + 8L
            val blockOffset = cdOffset - totalSize
            if (blockOffset < 0) return emptyList()

            val blockBytes = ByteArray(totalSize.toInt())
            raf.seek(blockOffset)
            raf.readFully(blockBytes)
            val bb = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getLong(0) != sizeOfBlock) return emptyList()

            // 3. Walk ID-value pairs inside [8, totalSize - 24)
            val pairsEnd = (totalSize - 24).toInt()
            var pos = 8
            var v2Certs: List<ByteArray> = emptyList()
            var v3Certs: List<ByteArray> = emptyList()

            while (pos + 12 <= pairsEnd) {
                val pairLen = bb.getLong(pos)
                pos += 8
                if (pairLen < 4 || pos + pairLen > pairsEnd) break
                val id = bb.getInt(pos)
                val valStart = pos + 4
                val valLen = (pairLen - 4).toInt()
                if (id == APK_SIGNATURE_SCHEME_V2_ID && v2Certs.isEmpty()) {
                    v2Certs = parseSignersCerts(blockBytes, valStart, valLen, isV3 = false)
                } else if (id == APK_SIGNATURE_SCHEME_V3_ID && v3Certs.isEmpty()) {
                    v3Certs = parseSignersCerts(blockBytes, valStart, valLen, isV3 = true)
                }
                pos += pairLen.toInt()
            }
            return if (v3Certs.isNotEmpty()) v3Certs else v2Certs
        }
    }

    private fun parseSignersCerts(data: ByteArray, offset: Int, length: Int, isV3: Boolean): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        val bb = ByteBuffer.wrap(data, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN)
        if (bb.remaining() < 4) return result
        val signersLen = bb.int
        if (signersLen <= 0 || signersLen > bb.remaining()) return result
        val signersEnd = bb.position() + signersLen

        while (bb.position() + 4 <= signersEnd) {
            val signerLen = bb.int
            if (signerLen <= 0 || bb.position() + signerLen > signersEnd) break
            val nextSignerPos = bb.position() + signerLen

            // signer -> signedData (length-prefixed)
            if (bb.position() + 4 <= nextSignerPos) {
                val signedDataLen = bb.int
                val signedDataEnd = bb.position() + signedDataLen
                if (signedDataLen > 0 && signedDataEnd <= nextSignerPos) {
                    // signedData -> digests (length-prefixed)
                    if (bb.position() + 4 <= signedDataEnd) {
                        val digestsLen = bb.int
                        if (digestsLen >= 0 && bb.position() + digestsLen <= signedDataEnd) {
                            bb.position(bb.position() + digestsLen)
                            // signedData -> certificates (length-prefixed sequence of length-prefixed X.509 DER)
                            if (bb.position() + 4 <= signedDataEnd) {
                                val certsLen = bb.int
                                val certsEnd = bb.position() + certsLen
                                if (certsLen > 0 && certsEnd <= signedDataEnd && bb.position() + 4 <= certsEnd) {
                                    val firstCertLen = bb.int
                                    if (firstCertLen > 0 && bb.position() + firstCertLen <= certsEnd) {
                                        val der = ByteArray(firstCertLen)
                                        bb.get(der)
                                        result += der
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Note: in v3, signedData still starts with digests -> certificates (same prefix layout as v2).
            @Suppress("UNUSED_EXPRESSION")
            isV3
            bb.position(nextSignerPos)
        }
        return result
    }

    /**
     * Classifies split APKs (DEX splits vs native-lib splits vs resource/asset splits) once
     * and caches the result to disk so multi-split Unity/Play Asset Delivery games (e.g. 34 splits)
     * do NOT feed asset-only ZIPs into PathClassLoader.
     */
    fun readOrBuildSplitIndex(
        pkgDir: File,
        splitFiles: List<File>,
        primaryAbi: String,
    ): SplitIndex {
        if (splitFiles.isEmpty()) {
            return SplitIndex(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
        val cacheFile = File(pkgDir, "splits_index.v1")
        val fingerprint = "$primaryAbi:${splitFiles.size}:${splitFiles.sumOf { it.length() }}:${splitFiles.firstOrNull()?.parent.orEmpty()}"
        readSplitCacheFile(cacheFile, fingerprint)?.let { return it }

        val dexSplits = ArrayList<String>()
        val libSplits = ArrayList<String>()
        val resSplits = ArrayList<String>()
        val allSplits = ArrayList<String>(splitFiles.size)
        val splitNames = ArrayList<String>(splitFiles.size)
        val libPrefix = "lib/$primaryAbi/"

        for (sp in splitFiles) {
            val path = sp.absolutePath
            allSplits += path
            val cleanName = sp.nameWithoutExtension
                .removePrefix("split_")
                .replace(Regex("^\\d+_"), "")
                .ifBlank { sp.nameWithoutExtension }
            splitNames += cleanName

            var hasDex = false
            var hasLib = false
            var hasResOrAssets = false
            runCatching {
                ZipFile(sp).use { zf ->
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val name = en.nextElement().name
                        if (!hasDex && name.startsWith("classes") && name.endsWith(".dex")) hasDex = true
                        if (!hasLib && name.startsWith(libPrefix) && name.endsWith(".so")) hasLib = true
                        if (!hasResOrAssets && (name == "resources.arsc" || name.startsWith("assets/") || name.startsWith("res/"))) {
                            hasResOrAssets = true
                        }
                        if (hasDex && hasLib && hasResOrAssets) break
                    }
                }
            }
            if (hasDex) dexSplits += path
            if (hasLib) libSplits += path
            if (hasResOrAssets || (!hasDex && !hasLib)) resSplits += path
        }

        val index = SplitIndex(dexSplits, libSplits, resSplits, allSplits, splitNames)
        runCatching { writeSplitCacheFile(cacheFile, fingerprint, index) }
        return index
    }

    private fun writeSplitCacheFile(file: File, fingerprint: String, idx: SplitIndex) {
        file.parentFile?.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(SPLIT_CACHE_MAGIC)
            out.writeUTF(fingerprint)
            fun writeList(list: List<String>) {
                out.writeInt(list.size)
                for (s in list) out.writeUTF(s)
            }
            writeList(idx.dexSplits)
            writeList(idx.libSplits)
            writeList(idx.resSplits)
            writeList(idx.allSplits)
            writeList(idx.splitNames)
        }
    }

    private fun readSplitCacheFile(file: File, expectedFingerprint: String): SplitIndex? {
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { inp ->
                if (inp.readInt() != SPLIT_CACHE_MAGIC) return null
                if (inp.readUTF() != expectedFingerprint) return null
                fun readList(): List<String> {
                    val n = inp.readInt()
                    if (n < 0 || n > 256) error("invalid count")
                    return List(n) { inp.readUTF() }
                }
                SplitIndex(
                    dexSplits = readList(),
                    libSplits = readList(),
                    resSplits = readList(),
                    allSplits = readList(),
                    splitNames = readList(),
                )
            }
        }.getOrNull()
    }
}
