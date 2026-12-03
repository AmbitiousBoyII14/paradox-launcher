/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * A terminal that runs commands inside the VM. Not a log viewer: every line you type goes through
 * ParadoxVmEngine.execShell, which is the same path a guest's own shell would take, so `id`, `uname -a`,
 * `ls /` and friends report what the VM actually is.
 */
package app.lawnchair.ui.preferences.destinations

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import com.paradox.vm.launcherhost.RootTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RootTerminalPreference(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var transcript by remember { mutableStateOf(RootTerminal.initialTranscript()) }
    var command by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    fun run(cmd: String) {
        if (cmd.isBlank() || busy) return
        busy = true
        transcript += "$ " + cmd + "\n"
        scope.launch {
            val out = withContext(Dispatchers.IO) { RootTerminal.run(cmd) }
            transcript += out.trimEnd() + "\n"
            busy = false
            command = ""
        }
    }

    PreferenceLayout(label = "Root terminal", modifier = modifier) {
        PreferenceGroup {
            ClickablePreference(
                label = "id",
                subtitle = "Who am I inside the VM",
                onClick = { run("id") },
            )
            ClickablePreference(
                label = "uname -a",
                subtitle = "What the VM says it is",
                onClick = { run("uname -a") },
            )
            ClickablePreference(
                label = "ls -l /",
                subtitle = "The guest root filesystem",
                onClick = { run("ls -l /") },
            )
        }
        PreferenceGroup(heading = "Terminal") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101418)),
                shape = RoundedCornerShape(12.dp),
            ) {
                Column(
                    modifier = Modifier
                        .height(320.dp)
                        .verticalScroll(scroll)
                        .padding(12.dp),
                ) {
                    Text(
                        text = transcript,
                        color = Color(0xFF9BE89B),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Card(
                    modifier = Modifier.weight(1f),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF101418)),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    BasicTextField(
                        value = command,
                        onValueChange = { command = it },
                        textStyle = TextStyle(
                            color = Color(0xFF9BE89B),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        singleLine = true,
                        decorationBox = { inner ->
                            if (command.isEmpty()) {
                                Text(
                                    text = if (busy) "running…" else "type a command",
                                    color = Color(0xFF6B7B6B),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                )
                            }
                            inner()
                        },
                    )
                }
                ClickablePreference(
                    label = if (busy) "…" else "Run",
                    modifier = Modifier.width(96.dp),
                    onClick = { run(command) },
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "If a command returns nothing, the VM is not booted — go back and tap Boot.",
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                color = Color(0xFF7A7A7A),
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}
