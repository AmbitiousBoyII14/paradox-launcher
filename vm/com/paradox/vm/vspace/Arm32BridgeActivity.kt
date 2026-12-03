/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.paradox.vm.engine.GuestAppEntry
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Seamless ARM32 Bridge Activity.
 *
 * Allows the 64-bit Universal Paradox VM (`com.paradox.vm`) to launch 32-bit-only (`armeabi-v7a`)
 * guest APKs directly from the unified Virtual Phone UI with one tap — zero re-importing and zero
 * manual app switching. Receives read-only FileProvider URIs for the base + split APKs, syncs them
 * into `com.paradox.vm.arm32`'s isolated VM directory (instant cache hit on repeat launches), extracts
 * `armeabi-v7a` native libraries into `lib/arm`, and immediately boots the guest in `:vp0..:vp3`.
 */
class Arm32BridgeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Verify signature match with caller if callingPackage is present (both universal & arm32
        // flavors are signed with the same Paradox VM keystore).
        val caller = callingPackage
        if (!caller.isNullOrBlank() && caller != packageName) {
            @Suppress("DEPRECATION")
            val sigMatch = runCatching {
                packageManager.checkSignatures(packageName, caller) == PackageManager.SIGNATURE_MATCH
            }.getOrDefault(false)
            if (!sigMatch) {
                VirtualSpaceDebugger.warn("ARM32_BRIDGE", "Rejected bridge request from untrusted caller: $caller", this)
                finish()
                return
            }
        }

        val action = intent?.action
        if (action != ACTION_BRIDGE_LAUNCH) {
            finish()
            return
        }

        val vmId = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_VM_ID).orEmpty().ifBlank { "vm_main" }
        val guestPkg = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG).orEmpty()
        val guestLabel = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL).orEmpty().ifBlank { guestPkg }
        val mainAct = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_TARGET_ACTIVITY).orEmpty()
        val fileNames = intent.getStringArrayExtra(EXTRA_BRIDGE_FILE_NAMES) ?: emptyArray()
        val fileSizes = intent.getLongArrayExtra(EXTRA_BRIDGE_FILE_SIZES) ?: LongArray(0)
        val clip = intent.clipData

        if (guestPkg.isBlank() || clip == null || clip.itemCount == 0) {
            VirtualSpaceDebugger.warn("ARM32_BRIDGE", "Invalid bridge launch payload (pkg=$guestPkg clip=${clip?.itemCount})", this)
            finish()
            return
        }

        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it)?.uri }
        if (uris.isEmpty()) {
            finish()
            return
        }

        val appCtx = applicationContext
        Thread {
            val res = runCatching {
                val safePkg = guestPkg.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val vmDir = File(appCtx.filesDir, "vms/$vmId").apply { mkdirs() }
                val pkgDir = File(vmDir, "rootfs/data/app/$safePkg").apply { mkdirs() }
                File(vmDir, "rootfs/data/data/$safePkg").mkdirs()
                File(vmDir, "rootfs/sdcard").mkdirs()

                var copiedAny = false
                uris.forEachIndexed { idx, uri ->
                    val name = fileNames.getOrNull(idx)?.takeIf { it.isNotBlank() }
                        ?: if (idx == 0) "base.apk" else "split_${idx - 1}.apk"
                    val expectedSize = fileSizes.getOrNull(idx) ?: -1L
                    val dest = File(pkgDir, name)
                    val cacheHit = dest.isFile && expectedSize > 0L && dest.length() == expectedSize
                    if (!cacheHit) {
                        if (dest.exists()) dest.setWritable(true, false)
                        copyUriToFile(uri, dest)
                        dest.setReadable(true, false)
                        dest.setWritable(false, false)
                        copiedAny = true
                    }
                }

                // Extract armeabi-v7a native .so libraries into lib/arm whenever APKs changed or lib/arm is empty
                val libDir = File(pkgDir, VirtualSpaceRuntime.currentProcessLibSubdir()).apply { mkdirs() }
                val existingLibs = libDir.listFiles()?.count { it.isFile && it.name.endsWith(".so") } ?: 0
                if (copiedAny || existingLibs == 0) {
                    val apks = buildList {
                        val base = File(pkgDir, "base.apk")
                        if (base.isFile) add(base)
                        pkgDir.listFiles()
                            ?.filter { it.isFile && it.name.startsWith("split_") && it.name.endsWith(".apk") }
                            ?.sortedBy { it.name }
                            ?.let { addAll(it) }
                    }
                    extractArm32NativeLibs(apks, libDir)
                }

                VirtualSpaceDebugger.log(
                    "ARM32_BRIDGE",
                    "Launching $guestLabel ($guestPkg) in native 32-bit engine (synced=${copiedAny}, uris=${uris.size})",
                    appCtx,
                )

                val entry = GuestAppEntry(
                    packageName = guestPkg,
                    label = guestLabel,
                    subtitle = "32-bit Bridged App",
                    isBuiltIn = false,
                    nativeAbis = listOf("armeabi-v7a"),
                    apkPathInGuest = "/data/app/$safePkg/base.apk",
                    mainActivity = mainAct,
                    sizeBytes = File(pkgDir, "base.apk").length(),
                )
                VirtualSpaceLauncher.launchApkFullScreen(appCtx, vmDir, vmId, entry).getOrThrow()
            }

            runOnUiThread {
                res.onFailure { err ->
                    VirtualSpaceDebugger.recordCrash(
                        context = appCtx,
                        guestLabel = guestLabel,
                        guestPkg = guestPkg,
                        stage = "ARM32 Bridge Sync",
                        throwable = err,
                    )
                    Toast.makeText(appCtx, "32-bit launch failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
                finish()
            }
        }.start()
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        contentResolver.openInputStream(uri)?.use { inp ->
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        } ?: error("Cannot read bridged APK URI: $uri")
        if (dest.exists()) {
            dest.setWritable(true, false)
            dest.delete()
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun extractArm32NativeLibs(apks: List<File>, libDir: File) {
        val preferPrefixes = listOf("lib/armeabi-v7a/", "lib/armeabi/")
        for (prefix in preferPrefixes) {
            var count = 0
            for (apk in apks) {
                runCatching {
                    ZipFile(apk).use { zip ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (e.isDirectory || !e.name.startsWith(prefix) || !e.name.endsWith(".so")) continue
                            val soName = e.name.substringAfterLast('/')
                            if (soName.isBlank()) continue
                            val outFile = File(libDir, soName)
                            if (outFile.isFile && e.size > 0L && outFile.length() == e.size) {
                                count++
                                continue
                            }
                            if (outFile.exists()) outFile.setWritable(true, false)
                            zip.getInputStream(e).use { inp ->
                                FileOutputStream(outFile).use { out -> inp.copyTo(out) }
                            }
                            outFile.setReadable(true, false)
                            outFile.setExecutable(true, false)
                            count++
                        }
                    }
                }
            }
            if (count > 0) return
        }
    }

    companion object {
        const val ACTION_BRIDGE_LAUNCH = "com.paradox.vm.action.ARM32_BRIDGE_LAUNCH"
        const val EXTRA_BRIDGE_FILE_NAMES = "paradox.bridge.file_names"
        const val EXTRA_BRIDGE_FILE_SIZES = "paradox.bridge.file_sizes"
    }
}
