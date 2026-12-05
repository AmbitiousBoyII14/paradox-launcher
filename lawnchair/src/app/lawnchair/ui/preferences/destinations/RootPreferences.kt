/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * Settings -> Root. Standalone, top level, exactly as asked — no longer buried under Home screen.
 *
 * Order on this page is the order of use: download+boot, then verify, then poke at it.
 *   Run / Boot        -> downloads the ROM, extracts it, plants su, boots the engine
 *   Root status       -> what is actually on disk right now
 *   Self test         -> runs real commands in the VM and quotes the output
 *   Root terminal     -> a shell inside the VM
 *   Install an APK    -> pick an APK and run it in a slot
 */
package app.lawnchair.ui.preferences.destinations

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lawnchair.ui.preferences.LocalNavController
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import app.lawnchair.ui.preferences.navigation.GoogleBridge as GoogleBridgeRoute
import app.lawnchair.ui.preferences.navigation.RootTerminal as RootTerminalRoute
import app.lawnchair.ui.preferences.navigation.VmApps as VmAppsRoute
import app.lawnchair.ui.preferences.navigation.VmGuest
import app.lawnchair.ui.preferences.navigation.VmRoot as VmRootRoute
import com.paradox.vm.launcherhost.LauncherControl
import com.paradox.vm.launcherhost.LauncherProvisioner
import com.paradox.vm.launcherhost.LauncherRootFlow
import com.paradox.vm.launcherhost.RootSelfTest
import com.paradox.vm.launcherhost.RootTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RootPreferences(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Writing the log bundle to /storage/emulated/0/Launcher needs storage access on 9/10 and
    // "All files access" on 11+. The switch below is the single place that asks for it; nothing is
    // requested behind the user's back.
    var externalWritable by remember {
        mutableStateOf(com.paradox.vm.vspace.VirtualSpaceDebugger.canWriteExternal(context))
    }
    val storageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        externalWritable = com.paradox.vm.vspace.VirtualSpaceDebugger.canWriteExternal(context)
    }
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    RootTerminal.attach(context)

    var rootEnabled by remember { mutableStateOf(LauncherControl.isRootEnabled(context)) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<LauncherProvisioner.Progress?>(null) }
    var status by remember { mutableStateOf(LauncherControl.rootStatusLine(context)) }
    var selfTest by remember { mutableStateOf("") }
    var booted by remember { mutableStateOf(LauncherProvisioner.isBooted(context)) }

    LaunchedEffect(busy) {
        if (!busy) status = LauncherControl.rootStatusLine(context)
    }

    PreferenceLayout(label = "Root", modifier = modifier) {
        PreferenceGroup {
            ClickablePreference(
                label = when {
                    busy -> "Working…"
                    !LauncherProvisioner.rootfs(context).resolve("bin/sh").isFile -> "Download and boot the VM"
                    !booted -> "Boot the VM"
                    else -> "Reboot the VM"
                },
                subtitle = "Fetches the Alpine rootfs (~3.7 MB), extracts it, installs su and boots the engine",
                onClick = {
                    if (busy) return@ClickablePreference
                    busy = true
                    progress = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            if (!LauncherProvisioner.rootfs(context).resolve("bin/sh").isFile) {
                                LauncherProvisioner.provisionAndBoot(context) { p -> progress = p }
                            } else {
                                LauncherProvisioner.bootOnly(context)
                            }
                        }
                        busy = false
                        booted = LauncherProvisioner.isBooted(context)
                        status = LauncherControl.rootStatusLine(context)
                        result.onSuccess {
                            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
                        }.onFailure {
                            Toast.makeText(
                                context,
                                "Failed: " + (it.message ?: it.javaClass.simpleName),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
            )
            ClickablePreference(
                label = "Stop the VM",
                subtitle = "Kill the engine processes; rootfs stays on disk",
                onClick = {
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { LauncherProvisioner.stop(context) }
                        booted = LauncherProvisioner.isBooted(context)
                        status = LauncherControl.rootStatusLine(context)
                        Toast.makeText(
                            context,
                            r.getOrElse { it.message ?: "stop failed" },
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }

        if (busy || progress != null) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                LinearProgressIndicator(
                    progress = { progress?.fraction ?: 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = progress?.let { it.step.name + " · " + it.message } ?: "starting…",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        PreferenceGroup(heading = "Root") {
            SwitchPreference(
                checked = rootEnabled,
                onCheckedChange = {
                    rootEnabled = it
                    LauncherControl.setRootEnabled(context, it)
                    if (it) LauncherRootFlow.prepareRoot(context)
                },
                label = "Enable VM root (su)",
                description = "Simulated uid 0 inside the VM's own rootfs. The phone itself is never rooted.",
            )
            ClickablePreference(
                label = "Root status",
                subtitle = status,
                onClick = {
                    Toast.makeText(context, LauncherControl.rootStatusDetail(context), Toast.LENGTH_LONG).show()
                },
            )
            ClickablePreference(
                label = "Run self test",
                subtitle = "Executes id, uname and a rootfs listing inside the VM and quotes the output",
                onClick = {
                    if (busy) return@ClickablePreference
                    busy = true
                    selfTest = "running…"
                    scope.launch {
                        val report = withContext(Dispatchers.IO) { RootSelfTest.run(context) }
                        busy = false
                        selfTest = report.toText()
                        status = LauncherControl.rootStatusLine(context)
                    }
                },
            )
            ClickablePreference(
                label = "Root terminal",
                subtitle = "A shell inside the VM — type anything",
                onClick = { navController.navigate(route = RootTerminalRoute) },
            )
        }

        if (selfTest.isNotBlank()) {
            PreferenceGroup(heading = "Self test") {
                Text(
                    text = selfTest,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                ClickablePreference(
                    label = "Copy report",
                    subtitle = "Paste it into the chat if something fails",
                    onClick = { LauncherControl.copyToClipboard(context, selfTest) },
                )
            }
        }

        PreferenceGroup(heading = "Google") {
            val googleState = LauncherControl.googleState(context)
            ClickablePreference(
                label = "Link Google to the VM",
                subtitle = googleState.headline,
                onClick = { navController.navigate(route = GoogleBridgeRoute) },
            )
            if (googleState.importedPackages.isEmpty()) {
                Text(
                    text = "No Google packages in the VM yet — guests fall back to microG, which cannot " +
                        "produce the server-signed ID token most games verify.",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        PreferenceGroup(heading = "Whole launcher") {
            var wholeVm by remember { mutableStateOf(LauncherControl.isWholeLauncherVm(context)) }
            SwitchPreference(
                checked = wholeVm,
                onCheckedChange = {
                    wholeVm = it
                    LauncherControl.setWholeLauncherVm(context, it)
                },
                label = "Run every app in the VM",
                description = if (wholeVm) {
                    "On — the launcher IS the VM. Every icon starts inside it; an app that is not in the " +
                        "VM yet is copied in from your phone the first time you tap it."
                } else {
                    "Off — only apps you added to the VM start there. Turn this on to make the VM the " +
                        "whole launcher instead of one corner of it."
                },
            )
            ClickablePreference(
                label = "Apps and routing",
                subtitle = "See where each app will start, and keep one on the phone if you want",
                onClick = { navController.navigate(route = VmAppsRoute) },
            )
        }

        PreferenceGroup(heading = "Guests") {
            ClickablePreference(
                label = "Install an APK into the VM",
                subtitle = "Its own file browser — pick an .apk / .xapk / .apks and it installs and " +
                    "launches inside the VM",
                onClick = { LauncherControl.openInstaller(context) },
            )
            val rows = LauncherControl.guestRows(context)
            if (rows.isEmpty()) {
                ClickablePreference(
                    label = "No apps in the VM yet",
                    subtitle = "Install one above — it appears on your home screen and its icon will " +
                        "start the VM copy",
                    onClick = {},
                )
            } else {
                for (row in rows) {
                    ClickablePreference(
                        label = row.label,
                        subtitle = humanSize(row.sizeBytes) +
                            (if (row.baseApkExists) "" else " · MISSING on disk") +
                            (if (row.routedThroughVm) " · routed through the VM" else " · phone copy opens"),
                        onClick = { navController.navigate(route = VmGuest(pkg = row.packageName)) },
                    )
                }
                Text(
                    text = "Tap an app to launch it, stop routing it, or remove it from the VM.",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        PreferenceGroup(heading = "Debugger") {
            SwitchPreference(
                checked = externalWritable,
                onCheckedChange = { want ->
                    if (!want) return@SwitchPreference
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        // Android 11+: this opens Settings -> All files access for the launcher.
                        LauncherControl.ensureLogFolderAccess(context)
                        Toast.makeText(
                            context,
                            "Turn on \"Allow access to manage all files\", then come back",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        storageLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                },
                label = "Save logs to /storage/emulated/0/Launcher",
                description = if (externalWritable) {
                    "Allowed — log bundles can be saved to that folder"
                } else {
                    "Needs All-files access. Tap to open the system setting; nothing else is requested."
                },
            )
            var debuggerEnabled by remember { mutableStateOf(LauncherControl.isDebuggerEnabled(context)) }
            SwitchPreference(
                checked = debuggerEnabled,
                onCheckedChange = {
                    debuggerEnabled = it
                    LauncherControl.setDebuggerEnabled(context, it)
                },
                label = "Runtime debugger",
                description = "Logs guest launches, hook decisions and boot steps to the runtime log.",
            )
            ClickablePreference(
                label = "Runtime log",
                subtitle = LauncherControl.logSummary(context),
                onClick = { LauncherControl.openDebugger(context) },
            )
            ClickablePreference(
                label = "Save a log bundle now",
                subtitle = "Writes paradox_logs_<date>.txt into the folder above",
                onClick = {
                    if (!com.paradox.vm.vspace.VirtualSpaceDebugger.canWriteExternal(context)) {
                        LauncherControl.ensureLogFolderAccess(context)
                        Toast.makeText(context, "Allow all-files access first, then tap again", Toast.LENGTH_LONG).show()
                        return@ClickablePreference
                    }
                    scope.launch {
                        val f = withContext(Dispatchers.IO) { LauncherControl.exportLogs(context) }
                        Toast.makeText(
                            context,
                            f?.let { "Saved: " + it.absolutePath } ?: "Could not write there",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                },
            )
            ClickablePreference(
                label = "Copy full log to clipboard",
                subtitle = "Every process's lines, ready to paste here",
                onClick = {
                    scope.launch {
                        val text = withContext(Dispatchers.IO) { LauncherControl.logText(context) }
                        LauncherControl.copyToClipboard(context, text)
                        Toast.makeText(context, text.length.toString() + " chars copied", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}

private fun humanSize(bytes: Long): String = when {
    bytes >= 1048576 -> String.format("%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format("%d KB", bytes / 1024)
    else -> "$bytes B"
}
