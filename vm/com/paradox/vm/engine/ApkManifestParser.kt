package com.paradox.vm.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

data class ParsedApkMetadata(
    val packageName: String,
    val versionName: String,
    val versionCode: Int,
    val minSdk: Int,
    val targetSdk: Int,
    val mainActivity: String,
    val permissions: List<String>,
    val dexCount: Int,
    val nativeAbis: List<String>,
    val sizeBytes: Long,
    val hasManifest: Boolean,
)

/**
 * Clean-room binary Android AXML (RES_XML_TYPE = 0x0003) and APK archive parser.
 * Parses real AndroidManifest.xml files directly from any .apk without relying on
 * host PackageManager so guest APKs stay 100% isolated inside the Paradox VM rootfs.
 */
object ApkManifestParser {

    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103
    private const val UTF8_FLAG = 1 shl 8

    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11

    fun inspectApk(apkFile: File, fallbackName: String = apkFile.nameWithoutExtension): ParsedApkMetadata {
        var dexCount = 0
        val abis = linkedSetOf<String>()
        var manifestBytes: ByteArray? = null

        ZipFile(apkFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val name = e.name
                if (name == "AndroidManifest.xml") {
                    manifestBytes = zf.getInputStream(e).use { it.readBytes() }
                } else if (name.endsWith(".dex") && !name.contains('/')) {
                    dexCount++
                } else if (name.startsWith("lib/") && name.endsWith(".so")) {
                    val parts = name.split('/')
                    if (parts.size >= 3) abis += parts[1]
                }
            }
        }

        val fallbackPkg = sanitizeFallbackPkg(fallbackName)
        val raw = manifestBytes
        if (raw == null || raw.size < 16) {
            return ParsedApkMetadata(
                packageName = fallbackPkg,
                versionName = "1.0",
                versionCode = 1,
                minSdk = 26,
                targetSdk = 34,
                mainActivity = "",
                permissions = emptyList(),
                dexCount = dexCount,
                nativeAbis = abis.toList(),
                sizeBytes = apkFile.length(),
                hasManifest = false,
            )
        }

        return parseBinaryManifest(
            bytes = raw,
            fallbackPkg = fallbackPkg,
            dexCount = dexCount,
            nativeAbis = abis.toList(),
            sizeBytes = apkFile.length(),
        )
    }

    internal fun parseBinaryManifest(
        bytes: ByteArray,
        fallbackPkg: String,
        dexCount: Int,
        nativeAbis: List<String>,
        sizeBytes: Long,
    ): ParsedApkMetadata {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes.size < 8) {
            return defaultMeta(fallbackPkg, dexCount, nativeAbis, sizeBytes, hasManifest = false)
        }
        val rootType = bb.getShort(0).toInt() and 0xFFFF
        if (rootType != RES_XML_TYPE) {
            return defaultMeta(fallbackPkg, dexCount, nativeAbis, sizeBytes, hasManifest = false)
        }
        val rootHdrSize = bb.getShort(2).toInt() and 0xFFFF
        val rootSize = bb.getInt(4).coerceAtMost(bytes.size)

        var strings: List<String> = emptyList()
        var pkgName = fallbackPkg
        var versionName = "1.0"
        var versionCode = 1
        var minSdk = 26
        var targetSdk = 34
        var firstActivity = ""
        var launcherActivity = ""
        var currentActivity = ""
        var inIntentFilter = false
        var filterHasMain = false
        var filterHasLauncher = false
        val perms = linkedSetOf<String>()

        fun normalizeClassName(rawName: String): String = when {
            rawName.startsWith('.') -> pkgName + rawName
            !rawName.contains('.') -> "$pkgName.$rawName"
            else -> rawName
        }

        var pos = rootHdrSize
        while (pos + 8 <= rootSize) {
            val cType = bb.getShort(pos).toInt() and 0xFFFF
            val cHdrSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val cSize = bb.getInt(pos + 4)
            if (cSize < 8 || pos + cSize > rootSize) break

            if (cType == RES_STRING_POOL_TYPE && cSize >= 28) {
                strings = parseStringPool(bytes, pos, cSize)
            } else if (cType == RES_XML_START_ELEMENT_TYPE && pos + 36 <= rootSize) {
                val elemNameIdx = bb.getInt(pos + 20)
                val attrStart = bb.getShort(pos + 24).toInt() and 0xFFFF
                val attrSize = bb.getShort(pos + 26).toInt() and 0xFFFF
                val attrCount = bb.getShort(pos + 28).toInt() and 0xFFFF
                val elemName = strings.getOrNull(elemNameIdx) ?: ""

                if (elemName == "intent-filter") {
                    inIntentFilter = true
                    filterHasMain = false
                    filterHasLauncher = false
                }

                var activityNameAttr = ""
                var aliasTargetAttr = ""

                val attrsBase = pos + cHdrSize + attrStart
                if (attrSize >= 20 && attrsBase >= pos) {
                    for (i in 0 until attrCount) {
                        val aOff = attrsBase + i * attrSize
                        if (aOff + 20 > pos + cSize) break
                        val attrNameIdx = bb.getInt(aOff + 4)
                        val rawValIdx = bb.getInt(aOff + 8)
                        val valType = bb.get(aOff + 15).toInt() and 0xFF
                        val valData = bb.getInt(aOff + 16)
                        val attrName = strings.getOrNull(attrNameIdx) ?: ""
                        val strVal = when {
                            valType == TYPE_STRING -> strings.getOrNull(valData) ?: strings.getOrNull(rawValIdx) ?: ""
                            rawValIdx >= 0 -> strings.getOrNull(rawValIdx) ?: ""
                            else -> ""
                        }
                        val intVal = if (valType == TYPE_INT_DEC || valType == TYPE_INT_HEX) valData else strVal.toIntOrNull()

                        when (elemName) {
                            "manifest" -> when (attrName) {
                                "package" -> if (strVal.contains('.')) pkgName = strVal
                                "versionName" -> if (strVal.isNotBlank()) versionName = strVal
                                "versionCode" -> if (intVal != null && intVal > 0) versionCode = intVal
                            }
                            "uses-sdk" -> when (attrName) {
                                "minSdkVersion" -> if (intVal != null && intVal > 0) minSdk = intVal
                                "targetSdkVersion" -> if (intVal != null && intVal > 0) targetSdk = intVal
                            }
                            "uses-permission" -> if (attrName == "name" && strVal.isNotBlank() && perms.size < 16) {
                                perms += strVal.substringAfterLast('.')
                            }
                            "activity" -> if (attrName == "name" && strVal.isNotBlank()) {
                                activityNameAttr = normalizeClassName(strVal)
                            }
                            "activity-alias" -> when (attrName) {
                                "targetActivity" -> if (strVal.isNotBlank()) aliasTargetAttr = normalizeClassName(strVal)
                                "name" -> if (strVal.isNotBlank() && activityNameAttr.isEmpty()) activityNameAttr = normalizeClassName(strVal)
                            }
                            "action" -> if (inIntentFilter && attrName == "name" && strVal == "android.intent.action.MAIN") {
                                filterHasMain = true
                            }
                            "category" -> if (inIntentFilter && attrName == "name" && strVal == "android.intent.category.LAUNCHER") {
                                filterHasLauncher = true
                            }
                        }
                    }
                }

                if (elemName == "activity" && activityNameAttr.isNotEmpty()) {
                    currentActivity = activityNameAttr
                    if (firstActivity.isEmpty() || (isHelperNonLauncherActivity(firstActivity) && !isHelperNonLauncherActivity(activityNameAttr))) {
                        firstActivity = activityNameAttr
                    }
                } else if (elemName == "activity-alias") {
                    currentActivity = aliasTargetAttr.ifEmpty { activityNameAttr }
                    if (currentActivity.isNotEmpty() &&
                        (firstActivity.isEmpty() || (isHelperNonLauncherActivity(firstActivity) && !isHelperNonLauncherActivity(currentActivity)))
                    ) {
                        firstActivity = currentActivity
                    }
                }
            } else if (cType == RES_XML_END_ELEMENT_TYPE && pos + 24 <= rootSize) {
                val elemNameIdx = bb.getInt(pos + 20)
                val elemName = strings.getOrNull(elemNameIdx) ?: ""
                if (elemName == "intent-filter") {
                    if (filterHasMain && filterHasLauncher && currentActivity.isNotEmpty() && launcherActivity.isEmpty()) {
                        launcherActivity = currentActivity
                    }
                    inIntentFilter = false
                    filterHasMain = false
                    filterHasLauncher = false
                } else if (elemName == "activity" || elemName == "activity-alias") {
                    currentActivity = ""
                }
            }
            pos += cSize
        }

        val mainActivity = launcherActivity.ifEmpty { firstActivity }

        return ParsedApkMetadata(
            packageName = pkgName,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            mainActivity = mainActivity,
            permissions = perms.toList(),
            dexCount = dexCount,
            nativeAbis = nativeAbis,
            sizeBytes = sizeBytes,
            hasManifest = true,
        )
    }

    private fun isHelperNonLauncherActivity(className: String): Boolean {
        return className.endsWith(".PlayCoreDialogWrapperActivity") ||
            className.endsWith(".ProxyBillingActivity") ||
            className.endsWith(".ProxyBillingActivityV2") ||
            className.endsWith(".SignInHubActivity") ||
            className.endsWith(".GoogleApiActivity")
    }

    private fun parseStringPool(bytes: ByteArray, chunkStart: Int, chunkSize: Int): List<String> {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = bb.getInt(chunkStart + 8)
        val flags = bb.getInt(chunkStart + 16)
        val stringsStart = bb.getInt(chunkStart + 20)
        if (stringCount <= 0 || stringCount > 65535) return emptyList()
        val isUtf8 = (flags and UTF8_FLAG) != 0
        val offsetsBase = chunkStart + 28
        val dataBase = chunkStart + stringsStart
        val chunkEnd = chunkStart + chunkSize
        val out = ArrayList<String>(stringCount)

        for (i in 0 until stringCount) {
            val offPos = offsetsBase + i * 4
            if (offPos + 4 > chunkEnd) break
            val rel = bb.getInt(offPos)
            val sPos = dataBase + rel
            if (sPos < dataBase || sPos >= chunkEnd) {
                out += ""
                continue
            }
            out += if (isUtf8) readUtf8String(bytes, sPos, chunkEnd) else readUtf16String(bytes, sPos, chunkEnd)
        }
        return out
    }

    private fun readUtf8String(bytes: ByteArray, start: Int, limit: Int): String {
        var p = start
        if (p >= limit) return ""
        val firstCharLen = bytes[p++].toInt() and 0xFF
        if ((firstCharLen and 0x80) != 0 && p < limit) p++
        if (p >= limit) return ""
        var byteLen = bytes[p++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0 && p < limit) {
            byteLen = ((byteLen and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
        }
        if (byteLen <= 0 || p + byteLen > limit) return ""
        return String(bytes, p, byteLen, Charsets.UTF_8)
    }

    private fun readUtf16String(bytes: ByteArray, start: Int, limit: Int): String {
        if (start + 2 > limit) return ""
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var p = start
        var charLen = bb.getShort(p).toInt() and 0xFFFF
        p += 2
        if ((charLen and 0x8000) != 0 && p + 2 <= limit) {
            val low = bb.getShort(p).toInt() and 0xFFFF
            charLen = ((charLen and 0x7FFF) shl 16) or low
            p += 2
        }
        val byteLen = charLen * 2
        if (byteLen <= 0 || p + byteLen > limit) return ""
        return String(bytes, p, byteLen, Charsets.UTF_16LE)
    }

    private fun sanitizeFallbackPkg(raw: String): String {
        val clean = raw.lowercase().replace(Regex("[^a-z0-9._]"), "_").trim('_', '.')
        return if (clean.contains('.')) clean else "com.paradox.user.${clean.ifBlank { "app" }}"
    }

    private fun defaultMeta(
        pkg: String,
        dexCount: Int,
        nativeAbis: List<String>,
        sizeBytes: Long,
        hasManifest: Boolean,
    ) = ParsedApkMetadata(
        packageName = pkg,
        versionName = "1.0",
        versionCode = 1,
        minSdk = 26,
        targetSdk = 34,
        mainActivity = "",
        permissions = emptyList(),
        dexCount = dexCount,
        nativeAbis = nativeAbis,
        sizeBytes = sizeBytes,
        hasManifest = hasManifest,
    )
}
