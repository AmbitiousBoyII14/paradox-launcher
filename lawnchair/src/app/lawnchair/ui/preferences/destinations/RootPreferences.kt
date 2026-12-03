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
import app.lawnchair.ui.preferences.navigation.RootTerminal as RootTerminalRoute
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
    // Writing the log bundle to /storage/emulated/0/Launcher needs storage access on 9/10, and
    // "All files access" on 11+. Asked once, from the launcher's own settings page.
    val storageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { /* result handled by the write itself; a failure is reported in the toast */ }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT <= 32) {
            val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (context.checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                storageLauncher.launch(perm)
            }
        }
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

        PreferenceGroup(heading = "Guests") {
            ClickablePreference(
                label = "Install an APK into the VM",
                subtitle = "Pick any .apk / .xapk / .apks and run it in a virtual slot",
                onClick = { LauncherControl.openInstaller(context) },
            )
        }

        PreferenceGroup(heading = "Debugger") {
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
                label = "Save logs to /storage/emulated/0/Launcher",
                subtitle = "Writes one bundle file you can open with any file manager",
                onClick = {
                    scope.launch {
                        val f = withContext(Dispatchers.IO) { LauncherControl.exportLogs(context) }
                        Toast.makeText(
                            context,
                            f?.let { "Saved: " + it.absolutePath } ?: "Could not write to /storage/emulated/0/Launcher",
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
