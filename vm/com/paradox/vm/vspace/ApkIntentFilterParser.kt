/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Fast binary AndroidManifest.xml (AXML) intent-filter action extractor with disk caching.
 *
 * Android's `PackageManager.getPackageArchiveInfo()` does NOT expose `<intent-filter><action>`
 * declarations for services or receivers, yet every GMS / Play Store / microG IPC bind uses
 * implicit action intents (e.g. `com.android.vending.licensing.ILicensingService`,
 * `com.google.android.gms.games.internal.connect.service.START`,
 * `com.google.android.c2dm.intent.REGISTER`).
 *
 * This parser extracts the complete action -> component class map directly from the APK's
 * binary `AndroidManifest.xml` in ~5 ms and caches it to `actions_index.v1` (< 1 ms warm read).
 */
object ApkIntentFilterParser {

    private const val CACHE_MAGIC = 0x50584132 // "PXA2"
    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_XML_TREE = 0x0003
    private const val CHUNK_START_TAG = 0x0102
    private const val CHUNK_END_TAG = 0x0103
    private const val TYPE_STRING = 0x03

    data class ComponentActionIndex(
        val packageName: String,
        val serviceActions: Map<String, String>,
        val receiverActions: Map<String, List<String>>,
        val activityActions: Map<String, String>,
        val activityAliases: Map<String, String> = emptyMap(),
        val activitySchemes: Map<String, String> = emptyMap(),
    ) {
        fun resolveServiceClass(action: String?): String? =
            if (action.isNullOrBlank()) null else serviceActions[action]

        fun resolveReceiverClasses(action: String?): List<String> =
            if (action.isNullOrBlank()) emptyList() else receiverActions[action].orEmpty()

        fun resolveActivityClass(action: String?): String? =
            if (action.isNullOrBlank()) null else activityActions[action]

        fun resolveActivityAlias(aliasClassName: String?): String? =
            if (aliasClassName.isNullOrBlank()) null else activityAliases[aliasClassName]

        fun resolveActivityByScheme(scheme: String?): String? =
            if (scheme.isNullOrBlank()) null else activitySchemes[scheme.lowercase()]

        fun isBrowserApp(): Boolean =
            activitySchemes.containsKey("http") || activitySchemes.containsKey("https")
    }

    fun readOrBuildIndex(pkgDir: File, apkFile: File): ComponentActionIndex =
        readOrBuildMergedIndex(pkgDir, apkFile, emptyList())

    /**
     * Milestone 21: Extracts & merges actions, `<activity-alias>` targets, and `<data android:scheme>`
     * handlers across BOTH `base.apk` and Play Feature Delivery DEX splits (e.g. Chrome's
     * `split_chrome.apk`, which declares `com.google.android.apps.chrome.Main` and `http`/`https`).
     */
    fun readOrBuildMergedIndex(
        pkgDir: File,
        baseApk: File,
        dexSplitPaths: List<String>,
    ): ComponentActionIndex {
        if (!baseApk.isFile) return ComponentActionIndex("", emptyMap(), emptyMap(), emptyMap())
        val validSplits = dexSplitPaths.map { File(it) }.filter { it.isFile }
        val cacheFile = File(pkgDir, "actions_index.v1")
        val fingerprint = buildString {
            append(baseApk.length()).append(':').append(baseApk.lastModified())
            for (sp in validSplits) {
                append('|').append(sp.name).append(':').append(sp.length()).append(':').append(sp.lastModified())
            }
        }
        readCache(cacheFile, fingerprint)?.let { return it }

        val parsedParts = ArrayList<ComponentActionIndex>(1 + validSplits.size)
        extractManifestBytes(baseApk)?.let { parsedParts += parseBinaryManifestActions(it) }
        for (sp in validSplits) {
            extractManifestBytes(sp)?.let { parsedParts += parseBinaryManifestActions(it) }
        }
        if (parsedParts.isEmpty()) return ComponentActionIndex("", emptyMap(), emptyMap(), emptyMap())

        val merged = mergeIndices(parsedParts)
        runCatching { writeCache(cacheFile, fingerprint, merged) }
        return merged
    }

    private fun extractManifestBytes(apkFile: File): ByteArray? = runCatching {
        ZipFile(apkFile).use { zf ->
            val ze = zf.getEntry("AndroidManifest.xml") ?: return@use null
            zf.getInputStream(ze).use { it.readBytes() }
        }
    }.getOrNull()

    internal fun mergeIndices(parts: List<ComponentActionIndex>): ComponentActionIndex {
        if (parts.isEmpty()) return ComponentActionIndex("", emptyMap(), emptyMap(), emptyMap())
        if (parts.size == 1) return parts[0]
        var pkg = ""
        val svc = LinkedHashMap<String, String>()
        val recv = LinkedHashMap<String, MutableList<String>>()
        val act = LinkedHashMap<String, String>()
        val aliases = LinkedHashMap<String, String>()
        val schemes = LinkedHashMap<String, String>()
        for (p in parts) {
            if (pkg.isBlank() && p.packageName.isNotBlank()) pkg = p.packageName
            p.serviceActions.forEach { (k, v) -> svc.putIfAbsent(k, v) }
            p.receiverActions.forEach { (k, list) ->
                val target = recv.getOrPut(k) { ArrayList() }
                list.forEach { if (it !in target) target += it }
            }
            p.activityActions.forEach { (k, v) -> act.putIfAbsent(k, v) }
            p.activityAliases.forEach { (k, v) -> aliases.putIfAbsent(k, v) }
            p.activitySchemes.forEach { (k, v) -> schemes.putIfAbsent(k, v) }
        }
        return ComponentActionIndex(pkg, svc, recv, act, aliases, schemes)
    }

    internal fun parseBinaryManifestActions(bytes: ByteArray): ComponentActionIndex {
        if (bytes.size < 16) return ComponentActionIndex("", emptyMap(), emptyMap(), emptyMap())
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = bb.getShort(0).toInt() and 0xFFFF
        if (rootType != CHUNK_XML_TREE) return ComponentActionIndex("", emptyMap(), emptyMap(), emptyMap())

        var pos = bb.getShort(2).toInt() and 0xFFFF
        var strings: List<String> = emptyList()

        var manifestPkg = ""
        var currentCompKind = "" // "service", "receiver", "activity", "activity-alias"
        var currentCompName = ""
        var inIntentFilter = false

        val serviceActions = LinkedHashMap<String, String>()
        val receiverActions = LinkedHashMap<String, MutableList<String>>()
        val activityActions = LinkedHashMap<String, String>()
        val activityAliases = LinkedHashMap<String, String>()
        val activitySchemes = LinkedHashMap<String, String>()

        while (pos + 8 <= bytes.size) {
            val chunkType = bb.getShort(pos).toInt() and 0xFFFF
            val headerSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = bb.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > bytes.size) break

            when (chunkType) {
                CHUNK_STRING_POOL -> {
                    strings = parseStringPool(bytes, pos, chunkSize)
                }
                CHUNK_START_TAG -> {
                    if (pos + headerSize + 20 <= pos + chunkSize) {
                        val nameIdx = bb.getInt(pos + headerSize + 4)
                        val attrStart = bb.getShort(pos + headerSize + 8).toInt() and 0xFFFF
                        val attrSize = bb.getShort(pos + headerSize + 10).toInt() and 0xFFFF
                        val attrCount = bb.getShort(pos + headerSize + 12).toInt() and 0xFFFF
                        val tagName = strings.getOrNull(nameIdx).orEmpty()

                        fun findAttr(targetAttrName: String): String? {
                            if (attrSize < 20) return null
                            val base = pos + headerSize + attrStart
                            for (i in 0 until attrCount) {
                                val aPos = base + i * attrSize
                                if (aPos + 20 > pos + chunkSize) break
                                val aNameIdx = bb.getInt(aPos + 4)
                                val aName = strings.getOrNull(aNameIdx)
                                if (aName == targetAttrName) {
                                    val rawValIdx = bb.getInt(aPos + 8)
                                    val valType = bb.get(aPos + 15).toInt() and 0xFF
                                    val valData = bb.getInt(aPos + 16)
                                    return when {
                                        rawValIdx >= 0 -> strings.getOrNull(rawValIdx)
                                        valType == TYPE_STRING && valData >= 0 -> strings.getOrNull(valData)
                                        else -> null
                                    }
                                }
                            }
                            return null
                        }

                        when (tagName) {
                            "manifest" -> {
                                manifestPkg = findAttr("package").orEmpty()
                            }
                            "service", "receiver", "activity", "activity-alias" -> {
                                currentCompKind = tagName
                                if (tagName == "activity-alias") {
                                    val aliasName = normalizeComponent(manifestPkg, findAttr("name"))
                                    val targetAct = normalizeComponent(manifestPkg, findAttr("targetActivity"))
                                    if (aliasName.isNotBlank() && targetAct.isNotBlank() && aliasName != targetAct) {
                                        activityAliases.putIfAbsent(aliasName, targetAct)
                                    }
                                    currentCompName = targetAct.ifBlank { aliasName }
                                } else {
                                    currentCompName = normalizeComponent(manifestPkg, findAttr("name"))
                                }
                                inIntentFilter = false
                            }
                            "intent-filter" -> {
                                if (currentCompKind.isNotEmpty() && currentCompName.isNotEmpty()) {
                                    inIntentFilter = true
                                }
                            }
                            "action" -> {
                                if (inIntentFilter && currentCompName.isNotEmpty()) {
                                    val actName = findAttr("name").orEmpty()
                                    if (actName.isNotBlank()) {
                                        when (currentCompKind) {
                                            "service" -> serviceActions.putIfAbsent(actName, currentCompName)
                                            "receiver" -> {
                                                val list = receiverActions.getOrPut(actName) { ArrayList() }
                                                if (currentCompName !in list) list += currentCompName
                                            }
                                            "activity", "activity-alias" -> activityActions.putIfAbsent(actName, currentCompName)
                                        }
                                    }
                                }
                            }
                            "data" -> {
                                if (inIntentFilter && currentCompName.isNotEmpty() &&
                                    (currentCompKind == "activity" || currentCompKind == "activity-alias")
                                ) {
                                    val scheme = findAttr("scheme")?.trim()?.lowercase().orEmpty()
                                    if (scheme.isNotBlank()) {
                                        activitySchemes.putIfAbsent(scheme, currentCompName)
                                    }
                                }
                            }
                        }
                    }
                }
                CHUNK_END_TAG -> {
                    if (pos + headerSize + 8 <= pos + chunkSize) {
                        val nameIdx = bb.getInt(pos + headerSize + 4)
                        val tagName = strings.getOrNull(nameIdx).orEmpty()
                        when (tagName) {
                            "intent-filter" -> inIntentFilter = false
                            "service", "receiver", "activity", "activity-alias" -> {
                                currentCompKind = ""
                                currentCompName = ""
                                inIntentFilter = false
                            }
                        }
                    }
                }
            }
            pos += chunkSize
        }

        return ComponentActionIndex(
            packageName = manifestPkg,
            serviceActions = serviceActions,
            receiverActions = receiverActions,
            activityActions = activityActions,
            activityAliases = activityAliases,
            activitySchemes = activitySchemes,
        )
    }

    private fun normalizeComponent(pkg: String, raw: String?): String {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return ""
        return when {
            name.startsWith('.') && pkg.isNotBlank() -> pkg + name
            !name.contains('.') && pkg.isNotBlank() -> "$pkg.$name"
            else -> name
        }
    }

    private fun parseStringPool(bytes: ByteArray, chunkStart: Int, chunkSize: Int): List<String> {
        if (chunkStart + 28 > bytes.size) return emptyList()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = bb.getInt(chunkStart + 8)
        val flags = bb.getInt(chunkStart + 16)
        val stringsStart = bb.getInt(chunkStart + 20)
        val isUtf8 = (flags and 0x100) != 0
        if (stringCount <= 0 || stringCount > 100_000) return emptyList()

        val offsetsBase = chunkStart + 28
        val dataBase = chunkStart + stringsStart
        val chunkEnd = chunkStart + chunkSize
        val out = ArrayList<String>(stringCount)

        for (i in 0 until stringCount) {
            val offPos = offsetsBase + i * 4
            if (offPos + 4 > chunkEnd) break
            val relOff = bb.getInt(offPos)
            val sPos = dataBase + relOff
            if (sPos < dataBase || sPos >= chunkEnd) {
                out += ""
                continue
            }
            if (isUtf8) {
                var p = sPos
                // Skip UTF-16 char length (1 or 2 bytes)
                val b0 = bytes[p++].toInt() and 0xFF
                if ((b0 and 0x80) != 0 && p < chunkEnd) p++
                // Read UTF-8 byte length (1 or 2 bytes)
                if (p >= chunkEnd) { out += ""; continue }
                var byteLen = bytes[p++].toInt() and 0xFF
                if ((byteLen and 0x80) != 0 && p < chunkEnd) {
                    byteLen = ((byteLen and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
                }
                val safeLen = byteLen.coerceAtMost((chunkEnd - p).coerceAtLeast(0))
                out += String(bytes, p, safeLen, Charsets.UTF_8)
            } else {
                var p = sPos
                if (p + 2 > chunkEnd) { out += ""; continue }
                var charLen = bb.getShort(p).toInt() and 0xFFFF
                p += 2
                if ((charLen and 0x8000) != 0 && p + 2 <= chunkEnd) {
                    charLen = ((charLen and 0x7FFF) shl 16) or (bb.getShort(p).toInt() and 0xFFFF)
                    p += 2
                }
                val safeBytes = (charLen * 2).coerceAtMost((chunkEnd - p).coerceAtLeast(0))
                out += String(bytes, p, safeBytes, Charsets.UTF_16LE)
            }
        }
        return out
    }

    private fun writeCache(file: File, fingerprint: String, idx: ComponentActionIndex) {
        file.parentFile?.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(CACHE_MAGIC)
            out.writeUTF(fingerprint)
            out.writeUTF(idx.packageName)
            out.writeInt(idx.serviceActions.size)
            idx.serviceActions.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
            out.writeInt(idx.receiverActions.size)
            idx.receiverActions.forEach { (k, list) ->
                out.writeUTF(k)
                out.writeInt(list.size)
                list.forEach { out.writeUTF(it) }
            }
            out.writeInt(idx.activityActions.size)
            idx.activityActions.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
            out.writeInt(idx.activityAliases.size)
            idx.activityAliases.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
            out.writeInt(idx.activitySchemes.size)
            idx.activitySchemes.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
        }
    }

    private fun readCache(file: File, expectedFingerprint: String): ComponentActionIndex? {
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { inp ->
                if (inp.readInt() != CACHE_MAGIC) return null
                if (inp.readUTF() != expectedFingerprint) return null
                val pkg = inp.readUTF()
                val sc = inp.readInt()
                if (sc < 0 || sc > 4096) return null
                val svc = LinkedHashMap<String, String>(sc)
                repeat(sc) { svc[inp.readUTF()] = inp.readUTF() }
                val rc = inp.readInt()
                if (rc < 0 || rc > 4096) return null
                val recv = LinkedHashMap<String, List<String>>(rc)
                repeat(rc) {
                    val act = inp.readUTF()
                    val n = inp.readInt()
                    val list = List(n) { inp.readUTF() }
                    recv[act] = list
                }
                val ac = inp.readInt()
                if (ac < 0 || ac > 4096) return null
                val actMap = LinkedHashMap<String, String>(ac)
                repeat(ac) { actMap[inp.readUTF()] = inp.readUTF() }
                val alc = inp.readInt()
                if (alc < 0 || alc > 4096) return null
                val aliasMap = LinkedHashMap<String, String>(alc)
                repeat(alc) { aliasMap[inp.readUTF()] = inp.readUTF() }
                val schc = inp.readInt()
                if (schc < 0 || schc > 4096) return null
                val schemeMap = LinkedHashMap<String, String>(schc)
                repeat(schc) { schemeMap[inp.readUTF()] = inp.readUTF() }
                ComponentActionIndex(pkg, svc, recv, actMap, aliasMap, schemeMap)
            }
        }.getOrNull()
    }
}
