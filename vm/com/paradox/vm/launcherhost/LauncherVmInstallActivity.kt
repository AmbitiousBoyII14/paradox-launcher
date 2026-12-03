/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The one thing the launcher needs to be a *VM* and not just a host: a way in.
 *
 * Deliberately not a screen. Lawnchair's UI is untouched, so this surfaces as an activity that owns
 * nothing but a system file picker:
 *
 *   pick an APK / XAPK / APKS  ->  install into the VM  ->  launch it full-screen in a :vpN slot
 *
 * It is exported so it can be reached from the launcher's existing gesture/intent plumbing (a
 * shortcut, a search action, an intent from another app, or `adb shell am start`). Opening the
 * launcher's own settings is never required to use it.
 */
package com.paradox.vm.launcherhost

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import com.paradox.vm.engine.ParadoxVmEngine
import com.paradox.vm.engine.VmInstance
import com.paradox.vm.vspace.VirtualSpaceDebugger
import com.paradox.vm.vspace.VirtualSpaceLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LauncherVmInstallActivity : Activity() {

    companion object {
        private const val TAG = "LAUNCHER_VM"
        private const val RC_PICK_APK = 4201
        private const val VM_ID = "vm_main"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LauncherVmHost.boot(applicationContext)
        pickApk()
    }

    private fun pickApk() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Not a single MIME type: XAPK/APKS bundles are commonly reported as
            // application/octet-stream or a zip, and filtering to apk only hides them.
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/vnd.android.package-archive",
                    "application/octet-stream",
                    "application/zip",
                ),
            )
        }
        try {
            startActivityForResult(intent, RC_PICK_APK)
        } catch (e: ActivityNotFoundException) {
            toast("No file picker on this device")
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_PICK_APK) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            finish()
            return
        }
        installAndLaunch(uri)
    }

    private fun installAndLaunch(uri: Uri) {
        val label = displayName(uri) ?: "guest.apk"
        toast("Installing $label into the VM…")
        scope.launch {
            val result = runCatching {
                val ctx = applicationContext
                val engine = ParadoxVmEngine(ctx)
                val vm = VmInstance(id = VM_ID, name = "Paradox VM")
                val staged = stageApk(uri, label)
                try {
                    val entry = engine.installGuestApkFromFile(
                        vm = vm,
                        sourceFile = staged,
                        friendlyLabel = label,
                        displayNameHint = label,
                    ).getOrThrow()
                    // Register it so its home-screen icon launches the GUEST from now on, not the
                    // phone copy. This is the bridge the icons were missing.
                    LauncherControl.markGuestPackage(ctx, entry.packageName)
                    val vmDir = engine.instanceDir(VM_ID)
                    VirtualSpaceLauncher.launchApkFullScreen(ctx, vmDir, VM_ID, entry).getOrThrow()
                    entry.label
                } finally {
                    staged.delete()
                }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { launched ->
                    VirtualSpaceDebugger.log(TAG, "launched $launched from the launcher picker", applicationContext)
                    toast("Launching $launched")
                }.onFailure { err ->
                    VirtualSpaceDebugger.warn(
                        TAG,
                        "install/launch from picker failed: ${err.javaClass.simpleName}: ${err.message}",
                        applicationContext,
                    )
                    toast("Failed: ${err.message ?: err.javaClass.simpleName}")
                }
                finish()
            }
        }
    }

    private fun stageApk(uri: Uri, label: String): File {
        val dir = File(cacheDir, "vm-import").apply { mkdirs() }
        val out = File(dir, label.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Could not open the selected file" }
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
