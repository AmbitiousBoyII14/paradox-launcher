/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.paradox.vm.MainActivity
import com.paradox.vm.ui.theme.ParadoxColors
import com.paradox.vm.ui.theme.ParadoxVmTheme
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Clean White & Cyan recovery & diagnostics screen shown in the main process if a guest APK
 * crashes. Always cleans up dead :vp* tasks and returns directly to MainActivity (never blank!).
 */
class VirtualSpaceCrashActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_APK = "apk"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_SUMMARY = "summary"
        private const val EXTRA_STACK = "stack"
        private const val EXTRA_SLOT = "slot"

        fun openFromCrash(
            context: Context,
            guestLabel: String,
            guestPkg: String,
            apkPath: String,
            errorTitle: String,
            throwable: Throwable,
            slotIndex: Int = -1,
        ) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val stack = sw.toString().take(4500)
            val root = VirtualSpaceDebugger.rootCause(throwable)
            val summary = VirtualSpaceDebugger.buildFriendlyHint(root, throwable)

            val i = Intent(context, VirtualSpaceCrashActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_LABEL, guestLabel)
                putExtra(EXTRA_PKG, guestPkg)
                putExtra(EXTRA_APK, apkPath)
                putExtra(EXTRA_TITLE, errorTitle)
                putExtra(EXTRA_SUMMARY, summary)
                putExtra(EXTRA_STACK, stack)
                putExtra(EXTRA_SLOT, slotIndex)
            }
            runCatching { context.startActivity(i) }
        }
    }

    private var crashedSlot: Int = -1

    private fun returnToParadoxVm() {
        // Kill any zombie crashed :vp* process so no blank StubActivity task stays behind!
        if (crashedSlot >= 0) {
            VirtualSpaceLauncher.killSlotProcess(this, crashedSlot)
        } else {
            VirtualSpaceLauncher.killAllVirtualProcesses(this)
        }
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(mainIntent)
        finishAndRemoveTask()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { "Guest App" }
        val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
        val apkPath = intent.getStringExtra(EXTRA_APK).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "$label stopped" }
        val summary = intent.getStringExtra(EXTRA_SUMMARY).orEmpty()
        val stack = intent.getStringExtra(EXTRA_STACK).orEmpty()
        crashedSlot = intent.getIntExtra(EXTRA_SLOT, -1)

        // Intercept system back button too so it NEVER reveals a blank stub screen!
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                returnToParadoxVm()
            }
        })

        setContent {
            ParadoxVmTheme {
                var showDetails by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(ParadoxColors.Background)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = CircleShape,
                        color = ParadoxColors.SurfaceVariant,
                        modifier = Modifier.size(56.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = ParadoxColors.PrimaryDark,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                    }

                    Text(title, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = ParadoxColors.TextPrimary)
                    if (pkg.isNotBlank()) {
                        Text(pkg, fontSize = 12.sp, color = ParadoxColors.PrimaryDark, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        "Auto-saved to paradox_crash_catcher.txt & paradox_runtime_debug.txt",
                        fontSize = 11.5.sp,
                        color = ParadoxColors.Secondary,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = ParadoxColors.Surface),
                        border = BorderStroke(1.dp, ParadoxColors.Outline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            summary,
                            modifier = Modifier.padding(16.dp),
                            fontSize = 13.5.sp,
                            color = ParadoxColors.TextPrimary,
                            lineHeight = 20.sp,
                        )
                    }

                    Button(
                        onClick = { returnToParadoxVm() },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ParadoxColors.Primary),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Back to Paradox VM", fontWeight = FontWeight.Bold)
                    }

                    // 1-Tap Save .txt to Downloads & Copy Log
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                VirtualSpaceDebugger.exportBothToDownloads(this@VirtualSpaceCrashActivity)
                                    .onSuccess { msg ->
                                        Toast.makeText(this@VirtualSpaceCrashActivity, msg, Toast.LENGTH_LONG).show()
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(this@VirtualSpaceCrashActivity, "Save failed: ${err.message}", Toast.LENGTH_SHORT).show()
                                    }
                            },
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.2.dp, ParadoxColors.Primary),
                        ) {
                            Icon(Icons.Rounded.Download, null, tint = ParadoxColors.PrimaryDark, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Save .txt", color = ParadoxColors.PrimaryDark, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Paradox Crash Log", "$title ($pkg)\n$summary\n\n$stack"))
                                Toast.makeText(this@VirtualSpaceCrashActivity, "Crash log copied!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ParadoxColors.Outline),
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, tint = ParadoxColors.TextSecondary, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy Log", color = ParadoxColors.TextPrimary, fontSize = 13.sp)
                        }
                    }

                    if (apkPath.isNotBlank() && File(apkPath).isFile) {
                        OutlinedButton(
                            onClick = {
                                VirtualSpaceLauncher.installViaAndroidSystem(this@VirtualSpaceCrashActivity, File(apkPath))
                            },
                            modifier = Modifier.fillMaxWidth().height(46.dp),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, ParadoxColors.Outline),
                        ) {
                            Icon(Icons.Rounded.PhoneAndroid, null, tint = ParadoxColors.PrimaryDark)
                            Spacer(Modifier.width(8.dp))
                            Text("Install Directly on Phone Instead", color = ParadoxColors.PrimaryDark, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    OutlinedButton(
                        onClick = { showDetails = !showDetails },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, ParadoxColors.Outline),
                    ) {
                        Text(
                            if (showDetails) "Hide Technical Stacktrace" else "Show Technical Stacktrace",
                            color = ParadoxColors.TextSecondary,
                            fontSize = 12.sp,
                        )
                    }

                    if (showDetails && stack.isNotBlank()) {
                        Card(
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = ParadoxColors.TerminalBg),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stack,
                                modifier = Modifier.padding(12.dp),
                                color = ParadoxColors.TerminalText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}
