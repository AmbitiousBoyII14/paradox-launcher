/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * The screen that was missing: Home screen settings -> Paradox VM.
 *
 * Nothing here is a new UI language. It is Lawnchair's own PreferenceLayout / PreferenceGroup /
 * ClickablePreference / SwitchPreference, in the same place and style as every other settings page,
 * so it looks like it shipped with the launcher — because from here on it does.
 */
package app.lawnchair.ui.preferences.destinations

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import com.android.launcher3.R
import com.paradox.vm.launcherhost.LauncherControl
import com.paradox.vm.launcherhost.LauncherRootFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ParadoxVmPreferences(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var rootState by remember { mutableStateOf(LauncherRootFlow.last) }
    var rootEnabled by remember { mutableStateOf(LauncherControl.isRootEnabled(context)) }
    var debuggerEnabled by remember { mutableStateOf(LauncherControl.isDebuggerEnabled(context)) }
    var provisioning by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    // Root preparation happens on a background thread at boot; this keeps the page honest while it
    // finishes instead of showing a stale "preparing".
    LaunchedEffect(Unit) {
        while (rootState?.rootfsReady != true) {
            delay(700)
            rootState = LauncherRootFlow.last
        }
    }

    PreferenceLayout(
        label = "Paradox VM",
        modifier = modifier,
    ) {
        PreferenceGroup {
            ClickablePreference(
                label = "Install an APK into the VM",
                subtitle = "Pick any .apk / .xapk / .apks and run it in a virtual slot",
                onClick = { LauncherControl.openInstaller(context) },
            )
            ClickablePreference(
                label = "Download the VM runtime",
                subtitle = if (provisioning) "Downloading…" else "Fetch the guest rootfs and native binaries into this app",
                onClick = {
                    provisioning = true
                    message = ""
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { LauncherControl.provisionVm(context) }
                        }
                        provisioning = false
                        rootState = LauncherRootFlow.last
                        message = result.fold(
                            onSuccess = { "VM runtime ready: $it" },
                            onFailure = { "VM download failed: ${it.message ?: it.javaClass.simpleName}" },
                        )
                    }
                },
            )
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
                subtitle = when {
                    rootState == null -> "Preparing at first launch…"
                    rootState?.suPresent == true -> "su=present · rootfs ready · native I/O hooked"
                    else -> "rootfs ready, su binary not found in nativeLibraryDir"
                },
                onClick = {
                    val detail = LauncherRootFlow.describe(context)
                    Toast.makeText(context, detail, Toast.LENGTH_LONG).show()
                },
            )
        }

        PreferenceGroup(heading = "Debugger") {
            SwitchPreference(
                checked = debuggerEnabled,
                onCheckedChange = {
                    debuggerEnabled = it
                    LauncherControl.setDebuggerEnabled(context, it)
                },
                label = "Runtime debugger",
                description = "Logs guest launches, hook decisions and the live Android version to the runtime log.",
            )
            ClickablePreference(
                label = "Runtime log",
                subtitle = LauncherControl.logSummary(context),
                onClick = { LauncherControl.openDebugger(context) },
            )
        }

        if (message.isNotBlank()) {
            PreferenceGroup(heading = "Last action") {
                ClickablePreference(
                    label = message,
                    subtitle = "Tap to copy",
                    onClick = { LauncherControl.copyToClipboard(context, message) },
                )
            }
        }
    }
}
