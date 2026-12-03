/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Clean-room extractor for Android split-APK bundle containers:
 *  - `.xapk` (APKPure: `manifest.json`, `<pkg>.apk` / `base.apk`, `config.*.apk`, `Android/obb/<pkg>/<file>.obb`, `icon.png`)
 *  - `.apks` (SAI / bundletool: `splits/base-master.apk`, `base.apk`, `split_*.apk`)
 *  - `.apkm` (APKMirror: `info.json`, `base.apk`, `split_*.apk`)
 *  - `.zip` archives containing nested `.apk` files without a top-level `AndroidManifest.xml`
 *
 * 100% pure JVM (uses only `java.util.zip.ZipFile` & `kotlinx.serialization.json`) so it is fully
 * unit-testable in JVM CI.
 */
object ApkBundleExtractor {
    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun JsonObject?.str(key: String): String =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    data class ExtractedBundle(
        val isBundle: Boolean,
        val baseApk: File,
        val splitApks: List<File>,
        val obbFiles: List<ExtractedObb>,
        val bundledIconFile: File?,
        val manifestLabel: String,
        val manifestPackageName: String,
        val stagingDir: File?,
    ) {
        fun cleanup() {
            stagingDir?.deleteRecursively()
        }
    }

    data class ExtractedObb(
        val file: File,
        val relativeInstallPath: String, // e.g. "Android/obb/com.example.game/main.1.com.example.game.obb"
    )

    private val KNOWN_ABI_SPLITS = mapOf(
        "arm64_v8a" to "arm64-v8a",
        "arm64-v8a" to "arm64-v8a",
        "armeabi_v7a" to "armeabi-v7a",
        "armeabi-v7a" to "armeabi-v7a",
        "armeabi" to "armeabi",
        "x86_64" to "x86_64",
        "x86" to "x86",
        "mips64" to "mips64",
        "mips" to "mips",
    )

    /**
     * Returns true when [archiveFile] is a split-APK bundle container (`.xapk`/`.apks`/`.apkm`/`.zip`)
     * rather than a standalone `.apk`. Inspects the actual ZIP entries so renamed files work too.
     */
    fun isBundleArchive(archiveFile: File, displayName: String = archiveFile.name): Boolean {
        if (!archiveFile.isFile || archiveFile.length() < 64) return false
        var hasTopManifest = false
        var hasNestedApk = false
        val ok = runCatching {
            ZipFile(archiveFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    if (name == "AndroidManifest.xml") {
                        hasTopManifest = true
                    } else if (!name.endsWith("/") && name.lowercase(Locale.US).endsWith(".apk")) {
                        hasNestedApk = true
                    }
                    if (hasTopManifest) break
                }
            }
            true
        }.getOrDefault(false)
        if (!ok) return false
        if (hasTopManifest) return false
        if (hasNestedApk) return true
        val lower = displayName.lowercase(Locale.US)
        return lower.endsWith(".xapk") || lower.endsWith(".apks") || lower.endsWith(".apkm")
    }

    /**
     * Inspects a bundle archive and unpacks its base APK, compatible split APKs, OBB files, and
     * optional `icon.png` into [stagingParentDir]. If [archiveFile] is already a regular `.apk`,
     * returns an [ExtractedBundle] with `isBundle = false` pointing straight to [archiveFile].
     */
    fun extractIfBundle(
        archiveFile: File,
        stagingParentDir: File,
        preferredAbi: String = "arm64-v8a",
        displayName: String = archiveFile.name,
    ): ExtractedBundle {
        if (!isBundleArchive(archiveFile, displayName)) {
            return ExtractedBundle(
                isBundle = false,
                baseApk = archiveFile,
                splitApks = emptyList(),
                obbFiles = emptyList(),
                bundledIconFile = null,
                manifestLabel = "",
                manifestPackageName = "",
                stagingDir = null,
            )
        }

        val stageDir = File(stagingParentDir, "bundle_stage_${System.currentTimeMillis()}_${archiveFile.name.hashCode() and 0xFFFF}")
        stageDir.mkdirs()

        var manifestJson: JsonObject? = null
        var infoJson: JsonObject? = null
        var bundledIcon: File? = null
        val extractedApks = mutableListOf<Pair<String, File>>() // (zipEntryName, file)
        val extractedObbs = mutableListOf<ExtractedObb>()

        try {
            ZipFile(archiveFile).use { zf ->
                val en = zf.entries()
                var apkSeq = 0
                while (en.hasMoreElements()) {
                    val ze = en.nextElement()
                    if (ze.isDirectory) continue
                    val rawName = ze.name.replace('\\', '/').trimStart('/')
                    if (rawName.isBlank() || rawName.contains("..")) continue
                    val lower = rawName.lowercase(Locale.US)

                    when {
                        lower == "manifest.json" -> {
                            runCatching {
                                val txt = zf.getInputStream(ze).bufferedReader().use { it.readText() }
                                manifestJson = jsonParser.parseToJsonElement(txt) as? JsonObject
                            }
                        }
                        lower == "info.json" -> {
                            runCatching {
                                val txt = zf.getInputStream(ze).bufferedReader().use { it.readText() }
                                infoJson = jsonParser.parseToJsonElement(txt) as? JsonObject
                            }
                        }
                        (lower == "icon.png" || lower.endsWith("/icon.png")) && bundledIcon == null -> {
                            val out = File(stageDir, "bundled_icon.png")
                            zf.getInputStream(ze).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                            if (out.isFile && out.length() > 32) bundledIcon = out
                        }
                        lower.endsWith(".apk") -> {
                            val leaf = rawName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                            val outName = if (File(stageDir, leaf).exists()) "${apkSeq}_$leaf" else leaf
                            apkSeq++
                            val out = File(stageDir, outName)
                            zf.getInputStream(ze).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                            if (out.isFile && out.length() >= 64) {
                                extractedApks += rawName to out
                            }
                        }
                        lower.endsWith(".obb") -> {
                            val leaf = rawName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                            val out = File(stageDir, "obb/$leaf")
                            out.parentFile?.mkdirs()
                            zf.getInputStream(ze).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                            if (out.isFile && out.length() > 0) {
                                extractedObbs += ExtractedObb(file = out, relativeInstallPath = rawName)
                            }
                        }
                    }
                }
            }

            if (extractedApks.isEmpty()) {
                error("Bundle archive '${displayName}' does not contain any .apk files")
            }

            val manifestPkg = manifestJson.str("package_name").ifBlank {
                infoJson.str("pname")
            }
            val manifestLabel = manifestJson.str("name").ifBlank {
                infoJson.str("app_name")
            }

            // Determine base APK candidate using XAPK manifest.json -> filename hints -> AXML inspection
            val manifestBaseFile = findManifestDeclaredBaseFile(manifestJson)
            val basePair = pickBaseApk(extractedApks, manifestBaseFile, manifestPkg)
            val baseFile = basePair.second

            // Filter split APKs: keep all non-ABI splits (density, locale, features) + ABI splits compatible with preferredAbi
            val rawSplits = extractedApks.filter { it.second.absolutePath != baseFile.absolutePath }
            val filteredSplits = filterSplitsForAbi(rawSplits, preferredAbi).map { it.second }

            // Reconcile OBB install paths from manifest.json expansions if present
            val resolvedObbs = resolveObbInstallPaths(extractedObbs, manifestJson, manifestPkg, baseFile)

            return ExtractedBundle(
                isBundle = true,
                baseApk = baseFile,
                splitApks = filteredSplits,
                obbFiles = resolvedObbs,
                bundledIconFile = bundledIcon,
                manifestLabel = manifestLabel,
                manifestPackageName = manifestPkg,
                stagingDir = stageDir,
            )
        } catch (t: Throwable) {
            stageDir.deleteRecursively()
            throw t
        }
    }

    private fun findManifestDeclaredBaseFile(manifestJson: JsonObject?): String? {
        val splits = manifestJson?.get("split_apks") as? JsonArray ?: return null
        for (elem in splits) {
            val item = elem as? JsonObject ?: continue
            val id = item.str("id").lowercase(Locale.US)
            val file = item.str("file")
            if (file.isNotBlank() && (id == "base" || id == "master" || id == "base_master")) {
                return file.replace('\\', '/').trimStart('/')
            }
        }
        return null
    }

    private fun pickBaseApk(
        extractedApks: List<Pair<String, File>>,
        manifestBaseEntry: String?,
        manifestPkg: String,
    ): Pair<String, File> {
        if (extractedApks.size == 1) return extractedApks.first()

        // 1. Exact match from manifest.json split_apks[id="base"]
        if (!manifestBaseEntry.isNullOrBlank()) {
            extractedApks.firstOrNull { (entry, _) ->
                entry.equals(manifestBaseEntry, ignoreCase = true) ||
                    entry.substringAfterLast('/').equals(manifestBaseEntry.substringAfterLast('/'), ignoreCase = true)
            }?.let { return it }
        }

        // 2. Standard base names (`base.apk`, `base-master.apk`, `<package_name>.apk`)
        val baseLeafNames = linkedSetOf("base.apk", "base-master.apk")
        if (manifestPkg.isNotBlank()) baseLeafNames += "${manifestPkg.lowercase(Locale.US)}.apk"
        extractedApks.firstOrNull { (entry, _) ->
            entry.substringAfterLast('/').lowercase(Locale.US) in baseLeafNames
        }?.let { return it }

        // 3. AXML manifest inspection: prefer an APK that is NOT a config/split APK and HAS DEX + launcher/main activity
        var bestScore = Int.MIN_VALUE
        var best = extractedApks.first()
        for (pair in extractedApks) {
            val leaf = pair.first.substringAfterLast('/').lowercase(Locale.US)
            val meta = runCatching { ApkManifestParser.inspectApk(pair.second) }.getOrNull()
            var score = 0
            if (meta != null && meta.hasManifest) score += 100
            if (meta != null && meta.dexCount > 0) score += 80
            if (meta != null && meta.mainActivity.isNotBlank()) score += 60
            if (leaf.startsWith("config.") || leaf.startsWith("split_config.") || leaf.contains(".config.")) score -= 120
            if (leaf.startsWith("split_")) score -= 40
            if (manifestPkg.isNotBlank() && meta?.packageName == manifestPkg) score += 30
            if (score > bestScore) {
                bestScore = score
                best = pair
            }
        }
        return best
    }

    /**
     * Keeps every non-ABI split (resources, density, language, dynamic feature modules) and only
     * ABI splits compatible with [preferredAbi]. If an archive has ABI splits and NONE match
     * [preferredAbi], keeps all splits so installation still preserves available libraries.
     */
    internal fun filterSplitsForAbi(
        splits: List<Pair<String, File>>,
        preferredAbi: String,
    ): List<Pair<String, File>> {
        val compatAbis = compatibleAbisFor(preferredAbi)
        val nonAbiSplits = mutableListOf<Pair<String, File>>()
        val abiSplits = mutableListOf<Pair<String, File>>()
        val matchingAbiSplits = mutableListOf<Pair<String, File>>()

        for (pair in splits) {
            val detectedAbi = detectSplitAbi(pair.first, pair.second)
            if (detectedAbi == null) {
                nonAbiSplits += pair
            } else {
                abiSplits += pair
                if (detectedAbi in compatAbis) {
                    matchingAbiSplits += pair
                }
            }
        }
        return if (matchingAbiSplits.isNotEmpty()) {
            nonAbiSplits + matchingAbiSplits
        } else {
            nonAbiSplits + abiSplits
        }
    }

    private fun detectSplitAbi(entryName: String, apkFile: File): String? {
        val lower = entryName.substringAfterLast('/').lowercase(Locale.US)
        for ((token, canonical) in KNOWN_ABI_SPLITS) {
            if (lower.contains(token)) return canonical
        }
        val abis = runCatching {
            val found = linkedSetOf<String>()
            ZipFile(apkFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        val parts = name.split('/')
                        if (parts.size >= 3) found += parts[1]
                    }
                }
            }
            found
        }.getOrDefault(emptySet())
        return if (abis.size == 1) abis.first() else null
    }

    private fun compatibleAbisFor(preferredAbi: String): Set<String> = when {
        preferredAbi.contains("arm64") -> setOf("arm64-v8a")
        preferredAbi == "armeabi-v7a" -> setOf("armeabi-v7a", "armeabi")
        preferredAbi == "x86_64" -> setOf("x86_64")
        preferredAbi == "x86" -> setOf("x86")
        else -> setOf(preferredAbi)
    }

    private fun resolveObbInstallPaths(
        extractedObbs: List<ExtractedObb>,
        manifestJson: JsonObject?,
        manifestPkg: String,
        baseApk: File,
    ): List<ExtractedObb> {
        if (extractedObbs.isEmpty()) return emptyList()
        val expMap = LinkedHashMap<String, String>()
        val expansions = manifestJson?.get("expansions") as? JsonArray
        if (expansions != null) {
            for (elem in expansions) {
                val obj = elem as? JsonObject ?: continue
                val f = obj.str("file").replace('\\', '/').trimStart('/')
                val installPath = obj.str("install_path").replace('\\', '/').trimStart('/')
                if (f.isNotBlank() && installPath.isNotBlank() && !installPath.contains("..")) {
                    expMap[f.lowercase(Locale.US)] = installPath
                    expMap[f.substringAfterLast('/').lowercase(Locale.US)] = installPath
                }
            }
        }
        val resolvedPkg = manifestPkg.ifBlank {
            runCatching { ApkManifestParser.inspectApk(baseApk).packageName }.getOrDefault("")
        }
        return extractedObbs.map { obb ->
            val rawLower = obb.relativeInstallPath.lowercase(Locale.US)
            val leaf = obb.file.name
            val mapped = expMap[rawLower]
                ?: expMap[leaf.lowercase(Locale.US)]
                ?: if (rawLower.startsWith("android/obb/")) {
                    obb.relativeInstallPath
                } else if (resolvedPkg.isNotBlank()) {
                    "Android/obb/$resolvedPkg/$leaf"
                } else {
                    "Android/obb/$leaf"
                }
            ExtractedObb(file = obb.file, relativeInstallPath = mapped)
        }
    }
}
