/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * Settings -> Root -> Apps
 *
 * This is where the launcher stops being "a launcher with a VM page" and becomes the VM.
 *
 * With "Run every app in the VM" on, every home-screen and drawer icon starts inside the VM. An app
 * that is not in the VM yet is copied in from the phone's own installation the first time you tap it,
 * so nothing silently falls back to the phone.
 *
 * What is deliberately NOT routed: the launcher itself, Settings, the phone/dialer/emergency surface,
 * and system packages that other apps bind to (Google Play services, WebView providers, the framework).
 * Pulling those into the VM would break signing in and break the phone at the same time.
 */
package app.lawnchair.ui.preferences.destinations

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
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
fun VmAppsPreferences(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var whole by remember { mutableStateOf(LauncherControl.isWholeLauncherVm(context)) }
    var routes by remember { mutableStateOf(LauncherControl.appRoutes(context)) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }

    fun reload() {
        routes = LauncherControl.appRoutes(context)
        whole = LauncherControl.isWholeLauncherVm(context)
    }

    PreferenceLayout(label = "Apps", modifier = modifier) {
        PreferenceGroup {
            SwitchPreference(
                checked = whole,
                onCheckedChange = {
                    whole = it
                    LauncherControl.setWholeLauncherVm(context, it)
                    reload()
                    Toast.makeText(
                        context,
                        if (it) "Every app now starts in the VM" else "Only apps you added to the VM start there",
                        Toast.LENGTH_LONG,
                    ).show()
                },
                label = "Run every app in the VM",
                description = if (whole) {
                    "On — every icon starts inside the VM. Apps that are not in it yet are copied in " +
                        "from your phone the first time you tap them."
                } else {
                    "Off — only apps installed through the installer start in the VM; everything else " +
                        "opens on the phone."
                },
            )
            ClickablePreference(
                label = "Bring all my apps into the VM now",
                subtitle = "Copies every launchable app into the VM ahead of time so the first tap is " +
                    "instant. Your phone's own installations are only read.",
                onClick = {
                    if (busy) return@ClickablePreference
                    busy = true
                    progress = 0f
                    note = ""
                    scope.launch {
                        val line = withContext(Dispatchers.IO) {
                            LauncherControl.importAllLaunchableApps(context) { done, total, label ->
                                progress = if (total == 0) 1f else done.toFloat() / total
                                progressText = if (label.isBlank()) "" else "$done/$total  $label"
                            }
                        }
                        busy = false
                        note = line
                        reload()
                    }
                },
            )
            if (busy) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text(text = progressText, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
            if (note.isNotBlank()) {
                Text(
                    text = note,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        PreferenceGroup(heading = "Always stays on the phone") {
            Text(
                text = "The launcher, Settings, the phone/dialer/emergency surface, and the system packages " +
                    "other apps bind to (Google Play services, WebView, the framework). Routing those into " +
                    "the VM would break sign-in and remove your ability to fix anything if the VM fails.",
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        PreferenceGroup(heading = if (whole) "Apps (tap to send one back to the phone)" else "Apps") {
            val shown = if (expanded) routes else routes.take(12)
            for (route in shown) {
                ClickablePreference(
                    label = route.label,
                    subtitle = buildString {
                        append(if (route.routedThroughVm) "starts in the VM" else "starts on the phone")
                        append(if (route.inVm) " · APK already in the VM" else " · copied in on first tap")
                        if (route.system) append(" · system app (kept on the phone)")
                    },
                    onClick = {
                        LauncherControl.setPhoneSide(context, route.packageName, route.routedThroughVm)
                        reload()
                        Toast.makeText(
                            context,
                            route.label + (if (route.routedThroughVm) " will open on the phone" else " will start in the VM"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
            if (routes.size > 12) {
                ClickablePreference(
                    label = if (expanded) "Show fewer" else "Show all " + routes.size + " apps",
                    subtitle = "",
                    onClick = { expanded = !expanded },
                )
            }
        }
    }
}
