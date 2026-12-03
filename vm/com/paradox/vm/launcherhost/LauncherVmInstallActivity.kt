/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * The way IN to the VM: get an APK, install it into the VM, launch it as a guest.
 *
 * History of this file: it started as a translucent, noHistory activity that flashed a toast and
 * finished. On any failure you landed back in the app that handed us the file, which then opened the
 * APK with the PHONE's installer — indistinguishable from "the VM opened it on my real phone", and the
 * failure itself was invisible.
 *
 * It now owns the whole path:
 *   - its own storage browser, so an APK is picked *inside* this screen (no system file manager, no
 *     ROM "open with" dialog, nothing that can install on the phone),
 *   - the system picker kept as a fallback button for scoped-storage cases,
 *   - a visible screen with a live log that never closes itself and never finishes on failure,
 *   - every step written to the runtime log AND mirrored to /storage/emulated/0/Launcher, so an
 *     attempt can always be proven to have reached us.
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
import android.os.Environment
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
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

    override fun onCreate(savedInstanceState: Bundle?) {
        LauncherVmHost.boot(applicationContext)
        // Home-screen icons are dispatched from here too, so "open this APK" never needs a phone app.
        if (LauncherControl.handleApkViewIntent(this, intent)) {
            super.onCreate(savedInstanceState)
            finish()
            return
        }
        super.onCreate(savedInstanceState)
        harnessWindow()
        buildAndShow()
    }

    companion object {
        private const val TAG = "LAUNCHER_VM"
        private const val RC_PICK_APK = 4201
        private const val VM_ID = "vm_main"
        private val APK_EXT = setOf("apk", "xapk", "apks", "apkm", "zip")
        const val EXTRA_FROM_SETTINGS = "paradox_from_settings"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var pickButton: Button
    private lateinit var browseButton: Button
    private lateinit var logBox: ScrollView
    private lateinit var stepsView: TextView
    private lateinit var contentHost: FrameLayout
    private val lines = StringBuilder()
    private var lastDir: File? = null

    /**
     * The ROM (vivo/OriginOS in the bug report) can hand a plain activity a transparent, 0x0 window,
     * which makes every screen below silently invisible. Force an opaque background and a real size so
     * this screen cannot be "opened but unseen" ever again.
     */
    private fun harnessWindow() {
        runCatching {
            window.setBackgroundDrawableResource(android.R.color.white)
            window.setDimAmount(0f)
            val dm = resources.displayMetrics
            window.setLayout((dm.widthPixels * 0.98f).toInt(), (dm.heightPixels * 0.92f).toInt())
        }
    }

    private fun buildAndShow() {
        // Proof of life: if this line is missing from the log, this screen was never opened and the
        // problem is upstream of it (a different entry point, or an old build still installed).
        log(
            "installer screen opened — pkg=" + packageName + " v" + versionNameSafe() +
                " intent=" + intent?.action,
        )

        contentHost = FrameLayout(this)
        contentHost.addView(buildMainUi())
        setContentView(contentHost)

        val incoming = intent?.data
        if (incoming != null) {
            installFromUri(incoming)
        }
    }

    // ------------------------------------------------------------------ UI

    private fun buildMainUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(14))
            setBackgroundColor(Color.WHITE)
        }

        root.addView(TextView(this).apply {
            text = "Install into the VM"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            setTextColor(Color.parseColor("#101418"))
        })
        root.addView(TextView(this).apply {
            text = "The APK is copied into the VM and launched there with root. Nothing is installed on " +
                "the phone and the phone's installer is never opened."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#5A6470"))
            setPadding(0, dp(6), 0, dp(14))
        })

        statusView = TextView(this).apply {
            text = "Pick an APK below"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.parseColor("#0B63CE"))
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(statusView)

        browseButton = Button(this).apply {
            text = "Browse my storage (recommended)"
            setOnClickListener { showBrowser(lastDir ?: lastBrowseDir()) }
        }
        root.addView(browseButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        pickButton = Button(this).apply {
            text = "Use the system file picker instead"
            setOnClickListener { pickApk() }
        }
        root.addView(pickButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(TextView(this).apply {
            text = "Steps"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#5A6470"))
            setPadding(0, dp(14), 0, dp(4))
        })

        stepsView = TextView(this).apply {
            text = "1  pick a file\n2  install into the VM\n3  launch it with root"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#101418"))
            setBackgroundColor(Color.parseColor("#F6F7F9"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        root.addView(stepsView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val spacer = android.view.View(this)
        root.addView(spacer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        logBox = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            visibility = View.GONE
        }
        logView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#9BE89B"))
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logBox.addView(logView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(logBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(Button(this).apply {
            text = "Show log"
            setOnClickListener {
                val showing = logBox.visibility == View.VISIBLE
                logBox.visibility = if (showing) View.GONE else View.VISIBLE
                text = if (showing) "Show log" else "Hide log"
            }
        })
        row.addView(Button(this).apply {
            text = "Copy log"
            setOnClickListener { copyLog() }
        })
        row.addView(Button(this).apply {
            text = "Close"
            setOnClickListener { finishAndRemoveTask() }
        })
        root.addView(row)

        return root
    }

    /**
     * In-app browser. This is the part that keeps the APK from escaping to a phone app.
     *
     * Deliberately plain but readable: a breadcrumb, then one row per file with the size and date that
     * actually decide which build of a game you are looking at, folders last so the APKs are on top.
     */
    private fun showBrowser(dir: File) {
        lastDir = dir
        val entries = runCatching { listEntries(dir) }.getOrDefault(emptyList())
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F6F7F9"))
        }

        // Breadcrumb: every level tappable.
        val crumbs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(12), dp(12), dp(4))
        }
        val parts = dir.absolutePath.trim('/').split('/')
        var acc = ""
        crumbs.addView(TextView(this).apply {
            text = "/"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#0B63CE"))
            setPadding(0, dp(8), dp(6), dp(8))
            setOnClickListener { showBrowser(File("/")) }
        })
        for (part in parts) {
            acc += "/" + part
            val target = File(acc)
            crumbs.addView(TextView(this).apply {
                text = part
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#0B63CE"))
                setPadding(dp(2), dp(8), dp(6), dp(8))
                setOnClickListener { if (target.isDirectory) showBrowser(target) }
            })
        }
        val crumbScroll = android.widget.HorizontalScrollView(this).apply {
            addView(crumbs)
        }
        view.addView(crumbScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val list = ListView(this)
        list.dividerHeight = dp(1)
        list.setBackgroundColor(Color.WHITE)
        if (entries.isEmpty()) {
            list.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_list_item_1,
                mutableListOf("Nothing here — no .apk / .xapk / .apks files in this folder"),
            )
        } else {
            list.adapter = BrowserAdapter(entries)
            list.setOnItemClickListener { _, _, position, _ ->
                val f = entries[position]
                if (f.isDirectory) {
                    showBrowser(f)
                } else {
                    contentHost.removeAllViews()
                    contentHost.addView(buildMainUiRebuilt())
                    installFromFile(f)
                }
            }
        }
        view.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(10))
        }
        row.addView(Button(this).apply {
            text = "Up"
            isEnabled = dir.parentFile != null
            setOnClickListener { dir.parentFile?.let { showBrowser(it) } }
        })
        row.addView(Button(this).apply {
            text = "Path…"
            setOnClickListener { askForPath(dir) }
        })
        row.addView(Button(this).apply {
            text = "Cancel"
            setOnClickListener {
                contentHost.removeAllViews()
                contentHost.addView(buildMainUiRebuilt())
            }
        })
        view.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        contentHost.removeAllViews()
        contentHost.addView(view)
        status(entries.size.toString() + " item(s) in " + dir.name)
    }

    /** Two-line rows: name above, size + date + type below. Folders are shown last. */
    private inner class BrowserAdapter(private val items: List<File>) : android.widget.BaseAdapter() {
        private val dateFmt = java.text.SimpleDateFormat("d MMM yyyy HH:mm", java.util.Locale.US)

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].absolutePath.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
            val ctx = this@LauncherVmInstallActivity
            val f = items[position]
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setBackgroundColor(Color.WHITE)
            }
            val title = TextView(ctx).apply {
                text = if (f.isDirectory) "📁  " + f.name else "📦  " + f.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Color.parseColor("#101418"))
                maxLines = 2
            }
            val meta = TextView(ctx).apply {
                text = if (f.isDirectory) "folder"
                else humanSize(f.length()) + "  ·  " + dateFmt.format(java.util.Date(f.lastModified()))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#5A6470"))
                setPadding(0, dp(2), 0, 0)
            }
            box.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            box.addView(meta, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return box
        }
    }

    /** The main UI instance is stateful; rebuild it when coming back from the browser. */
    private fun buildMainUiRebuilt(): View {
        val v = buildMainUi()
        logView.text = lines.toString()
        return v
    }

    private fun listEntries(dir: File): List<File> {
        val all = dir.listFiles()?.toMutableList() ?: mutableListOf()
        all.removeAll { it.name.startsWith(".") }
        val dirs = all.filter { it.isDirectory && it.name != "Android" }
            .sortedBy { it.name.lowercase() }
        val files = all.filter { f ->
            !f.isDirectory && APK_EXT.contains(f.extension.lowercase())
        }.sortedByDescending { it.lastModified() }
        // APKs first — the user came here for one.
        return files + dirs
    }

    private fun lastBrowseDir(): File {
        val candidates = listOf(
            File(Environment.getExternalStorageDirectory(), "Download"),
            File("/storage/emulated/0/Download"),
            Environment.getExternalStorageDirectory(),
            File("/storage/emulated/0"),
        )
        return candidates.firstOrNull { it.isDirectory } ?: filesDir
    }

    private fun askForPath(current: File) {
        val input = EditText(this).apply {
            setText(current.absolutePath)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this)
            .setTitle("APK or folder path")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                val f = File(input.text.toString().trim())
                when {
                    f.isDirectory -> showBrowser(f)
                    f.isFile -> {
                        contentHost.removeAllViews()
                        contentHost.addView(buildMainUiRebuilt())
                        installFromFile(f)
                    }
                    else -> status("No such file or folder: " + f.absolutePath, error = true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun status(text: String, error: Boolean = false) {
        runOnUiThread {
            statusView.text = text
            statusView.setTextColor(Color.parseColor(if (error) "#C0392B" else "#0B63CE"))
        }
    }

    /** The three steps, with a tick as each one lands. Replaces an empty black rectangle. */
    private var stepDone = 0
    private var stepNote = ""

    private fun step(n: Int, note: String = "") {
        stepDone = maxOf(stepDone, n)
        if (note.isNotBlank()) stepNote = note
        runOnUiThread {
            if (!::stepsView.isInitialized) return@runOnUiThread
            val labels = listOf("pick a file", "install into the VM", "launch it with root")
            val sb = StringBuilder()
            labels.forEachIndexed { i, label ->
                val mark = if (i + 1 <= stepDone) "✓" else "•"
                sb.append(mark).append("  ").append(i + 1).append("  ").append(label)
                if (i + 1 == stepDone && stepNote.isNotBlank()) sb.append(" — ").append(stepNote)
                sb.append('\n')
            }
            stepsView.text = sb.toString().trimEnd()
        }
    }

    private fun log(line: String) {
        synchronized(lines) {
            lines.append(line).append('\n')
        }
        runOnUiThread { if (::logView.isInitialized) logView.text = lines.toString() }
        runCatching { VirtualSpaceDebugger.log(TAG, line, applicationContext) }
    }

    private fun copyLog() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Paradox VM", lines.toString()))
        status("Log copied to clipboard")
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
            log("opening the system picker")
            startActivityForResult(intent, RC_PICK_APK)
        } catch (e: ActivityNotFoundException) {
            status("No system file picker on this device — use Browse my storage", error = true)
            log("system picker missing: " + e.message)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_PICK_APK) return
        val uri = data?.data
        log("system picker returned resultCode=" + resultCode + " uri=" + uri)
        if (resultCode != RESULT_OK || uri == null) {
            status("Nothing picked — nothing was installed anywhere")
            return
        }
        installFromUri(uri)
    }

    // ------------------------------------------------------------- installing

    private fun installFromUri(uri: Uri) {
        val label = displayName(uri) ?: "guest.apk"
        install(label) {
            val dir = File(cacheDir, "vm-import").apply { mkdirs() }
            File(dir, label.replace(Regex("[^A-Za-z0-9._-]"), "_")).also { out ->
                contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Could not open the selected file" }
                    out.outputStream().use { input.copyTo(it) }
                }
            }
        }
    }

    private fun installFromFile(file: File) {
        install(file.name) {
            // Already a plain file: no copy needed unless it sits somewhere we cannot read twice.
            if (file.canRead()) file else {
                val dir = File(cacheDir, "vm-import").apply { mkdirs() }
                File(dir, file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")).also { out ->
                    file.inputStream().use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                }
            }
        }
    }

    private fun install(label: String, stage: () -> File) {
        status("Installing " + label + " into the VM…")
        log("pick: " + label)
        step(1, label)
        browseButton.isEnabled = false
        pickButton.isEnabled = false
        scope.launch {
            val result = runCatching {
                val ctx = applicationContext
                val staged = stage()
                log("staged " + staged.length() + " B at " + staged.absolutePath)
                require(staged.length() > 0) { "The selected file is empty" }
                val engine = ParadoxVmEngine(ctx)
                val vm = VmInstance(id = VM_ID, name = "Paradox VM")
                status("Installing…")
                val entry = engine.installGuestApkFromFile(
                    vm = vm,
                    sourceFile = staged,
                    friendlyLabel = label.substringBeforeLast('.').ifBlank { label },
                    displayNameHint = label,
                ).getOrThrow()
                log("installed: " + entry.packageName + " (" + entry.label + ")")
                step(2, entry.packageName)
                status("Installed " + entry.packageName)
                LauncherControl.markGuestPackage(ctx, entry.packageName)
                log("registered as a VM guest — its icon on the home screen will start the VM copy")
                status("Launching " + entry.label + " in the VM…")
                val vmDir = engine.instanceDir(VM_ID)
                VirtualSpaceLauncher.launchApkFullScreen(ctx, vmDir, VM_ID, entry).getOrThrow()
                log("launch intent sent to the VM slot process")
                step(3, entry.label)
                entry.label
            }
            withContext(Dispatchers.Main) {
                browseButton.isEnabled = true
                pickButton.isEnabled = true
                result.onSuccess { launched ->
                    status("Launched " + launched + " in the VM")
                    step(3, launched)
                }.onFailure { err ->
                    val root = VirtualSpaceDebugger.rootCause(err)
                    val msg = root.message ?: root.javaClass.simpleName
                    status("Failed: " + msg, error = true)
                    log("FAILED: " + root.javaClass.simpleName + ": " + msg)
                    root.cause?.let { log("  caused by: " + it.javaClass.simpleName + ": " + it.message) }
                    // Deliberately no finish(): the failure stays on screen.
                    showFailure(root)
                }
            }
        }
    }

    private fun showFailure(err: Throwable) {
        AlertDialog.Builder(this)
            .setTitle("Could not install into the VM")
            .setMessage(
                (err.message ?: err.javaClass.simpleName) +
                    "\n\nThe APK was NOT installed on your phone and the phone's installer was not " +
                    "opened. Copy the log if this keeps happening.",
            )
            .setPositiveButton("Copy log") { _, _ -> copyLog() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun versionNameSafe(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1048576 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%d KB", bytes / 1024)
        else -> bytes.toString() + " B"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
