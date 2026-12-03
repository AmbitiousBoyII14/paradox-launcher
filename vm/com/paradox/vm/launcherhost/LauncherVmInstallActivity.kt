/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The way IN to the VM: pick an APK, install it into the VM, launch it as a guest.
 *
 * This used to be a transparent, noHistory activity that flashed a toast and finished. When it failed
 * you were dropped straight back into whatever app handed us the file — which then opened it on the
 * PHONE, and it looked like the VM had installed it "wrong". It also hid its own errors.
 *
 * Now it is a real, visible screen that stays put and tells you what it is doing:
 *   pick -> Installing… -> Installed <pkg> -> Launching…   or   a red error line you can read and copy.
 * It never opens the phone's installer and it never hands the APK back to the caller.
 */
package com.paradox.vm.launcherhost

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var pickButton: Button
    private val lines = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LauncherVmHost.boot(applicationContext)
        setContentView(buildUi())

        // If we were started by a VIEW intent on an APK, go straight to work; otherwise ask for a file.
        val incoming = intent?.data
        if (incoming != null) {
            installAndLaunch(incoming)
        } else {
            pickApk()
        }
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
            setBackgroundColor(Color.WHITE)
        }

        root.addView(TextView(this).apply {
            text = "Install into the VM"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(Color.parseColor("#101418"))
        })

        root.addView(TextView(this).apply {
            text = "The APK is copied into the VM and launched there with root. Nothing is installed on the phone."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#5A6470"))
            setPadding(0, dp(8), 0, dp(16))
        })

        statusView = TextView(this).apply {
            text = "Starting…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#0B63CE"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusView)

        pickButton = Button(this).apply {
            text = "Choose an APK / XAPK / APKS"
            setOnClickListener { pickApk() }
        }
        root.addView(pickButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val logBox = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        logView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#9BE89B"))
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logBox.addView(logView, ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(logBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        row.addView(Button(this).apply {
            text = "Copy log"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Paradox VM", lines.toString()))
                statusView.text = "Log copied to clipboard"
            }
        })
        row.addView(Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        })
        root.addView(row)

        return root
    }

    private fun status(text: String, error: Boolean = false) {
        runOnUiThread {
            statusView.text = text
            statusView.setTextColor(Color.parseColor(if (error) "#C0392B" else "#0B63CE"))
        }
    }

    private fun log(line: String) {
        synchronized(lines) {
            lines.append(line).append('\n')
            runOnUiThread {
                logView.text = lines.toString()
                VirtualSpaceDebugger.log(TAG, line, applicationContext)
            }
        }
    }

    // --------------------------------------------------------------- picking

    private fun pickApk() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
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
            status("No file picker on this device", error = true)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_PICK_APK) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            status("No file chosen — the phone's installer was NOT used")
            return
        }
        installAndLaunch(uri)
    }

    // ------------------------------------------------------------- installing

    private fun installAndLaunch(uri: Uri) {
        val label = displayName(uri) ?: "guest.apk"
        status("Installing " + label + " into the VM…")
        log("pick: " + label + " (" + uri + ")")
        pickButton.isEnabled = false
        scope.launch {
            val result = runCatching {
                val ctx = applicationContext
                val engine = ParadoxVmEngine(ctx)
                val vm = VmInstance(id = VM_ID, name = "Paradox VM")
                log("staging file…")
                val staged = stageApk(uri, label)
                log("staged " + staged.length() + " B at " + staged.absolutePath)
                try {
                    status("Installing…")
                    val entry = engine.installGuestApkFromFile(
                        vm = vm,
                        sourceFile = staged,
                        friendlyLabel = label.replace(".apk", "").replace(".xapk", "").replace(".apks", ""),
                        displayNameHint = label,
                    ).getOrThrow()
                    log("installed: " + entry.packageName + " (" + entry.label + ")")
                    status("Installed " + entry.packageName)
                    LauncherControl.markGuestPackage(ctx, entry.packageName)
                    log("registered as a VM guest — its home icon will now start the VM copy")
                    status("Launching " + entry.label + " in the VM…")
                    val vmDir = engine.instanceDir(VM_ID)
                    VirtualSpaceLauncher.launchApkFullScreen(ctx, vmDir, VM_ID, entry).getOrThrow()
                    log("launch intent sent to slot process")
                    entry.label
                } finally {
                    staged.delete()
                }
            }
            withContext(Dispatchers.Main) {
                pickButton.isEnabled = true
                result.onSuccess { launched ->
                    status("Launched " + launched + " in the VM")
                }.onFailure { err ->
                    val root = VirtualSpaceDebugger.rootCause(err)
                    val msg = root.message ?: root.javaClass.simpleName
                    status("Failed: " + msg, error = true)
                    log("FAILED: " + root.javaClass.simpleName + ": " + msg)
                    showFailure(root)
                }
            }
        }
    }

    /** A readable failure instead of a vanishing toast. */
    private fun showFailure(err: Throwable) {
        AlertDialog.Builder(this)
            .setTitle("Could not install into the VM")
            .setMessage(
                (err.message ?: err.javaClass.simpleName) +
                    "\n\nThe APK was NOT installed on your phone. Copy the log if this keeps happening.",
            )
            .setPositiveButton("Copy log") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Paradox VM", lines.toString()))
            }
            .setNegativeButton("Close", null)
            .show()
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
