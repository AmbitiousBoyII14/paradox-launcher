/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * One app in the VM. Reached from Root -> Guests.
 *
 * Everything here is real state read off disk, not a label: whether the guest's APK is actually in the
 * VM's rootfs, how big it is, whether its home-screen icon is routed through the VM, and whether the
 * phone's Google bridge can reach it.
 */
package app.lawnchair.ui.preferences.destinations

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import com.paradox.vm.launcherhost.LauncherControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VmGuestPreferences(pkg: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun row() = LauncherControl.guestRows(context).firstOrNull { it.packageName == pkg }
    var state by remember { mutableStateOf(row()) }
    var routed by remember { mutableStateOf(LauncherControl.guestPackages(context).contains(pkg)) }

    fun refresh() {
        state = row()
        routed = LauncherControl.guestPackages(context).contains(pkg)
    }

    PreferenceLayout(label = state?.label ?: pkg, modifier = modifier) {
        if (state == null) {
            PreferenceGroup {
                Text(
                    text = "$pkg is no longer in the VM.",
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            return@PreferenceLayout
        }

        PreferenceGroup(heading = "In the VM") {
            ClickablePreference(
                label = "Launch in the VM",
                subtitle = "Runs the copy that lives inside the VM, with VM root",
                onClick = {
                    val ok = LauncherControl.interceptLaunch(context, pkg, null)
                    if (!ok) Toast.makeText(context, "Could not start it in the VM", Toast.LENGTH_LONG).show()
                },
            )
            SwitchPreference(
                checked = routed,
                onCheckedChange = {
                    routed = it
                    if (it) LauncherControl.markGuestPackage(context, pkg)
                    else LauncherControl.unmarkGuestPackage(context, pkg)
                },
                label = "Home-screen icon starts the VM copy",
                description = "Off: the icon opens the phone's own copy, if one is installed.",
            )
        }

        PreferenceGroup(heading = "Details") {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                val s = state!!
                Text(text = pkg, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                Text(
                    text = "size   " + human(s.sizeBytes),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "apk    " + if (s.baseApkExists) "present in the VM rootfs" else "MISSING — reinstall it",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "routed " + if (s.routedThroughVm) "through the VM" else "not routed (phone copy opens)",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                val state = LauncherControl.googleState(context)
                Text(
                    text = "google " + state.headline,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        PreferenceGroup(heading = "Remove") {
            ClickablePreference(
                label = "Remove from the VM",
                subtitle = "Deletes the VM's copy and stops routing its icon. The phone's own app, if any, " +
                    "is left completely alone.",
                onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { LauncherControl.removeGuest(context, pkg) }
                        refresh()
                        Toast.makeText(
                            context,
                            if (ok) "Removed from the VM" else "Nothing to delete in the VM",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }
}

private fun human(bytes: Long): String = when {
    bytes >= 1048576 -> String.format("%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format("%d KB", bytes / 1024)
    else -> "$bytes B"
}
