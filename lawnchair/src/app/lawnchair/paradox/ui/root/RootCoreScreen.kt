package app.lawnchair.paradox.root.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Error
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lawnchair.paradox.root.RootCore
import java.io.File
import kotlinx.coroutines.launch

/**
 * Paradox Launcher — RootCore Panel
 *
 * Material You / Pixel-style UI for root management.
 * Only shown when root is available.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootCoreScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val rootState by RootCore.rootState.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Status", "Terminal", "File Manager", "Device Tools", "History")

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Outlined.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "RootCore",
                            style = MaterialTheme.typography.headlineSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            ScrollableTabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { index, label ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(label) },
                    )
                }
            }

            AnimatedContent(targetState = selectedTab) { tab ->
                when (tab) {
                    0 -> StatusTab(rootState)
                    1 -> TerminalTab()
                    2 -> FileManagerTab()
                    3 -> DeviceToolsTab()
                    4 -> HistoryTab()
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Status tab
// ---------------------------------------------------------------------------

@Composable
private fun StatusTab(rootState: RootCore.RootState) {
    val granted = rootState == RootCore.RootState.Granted
    val tint by animateColorAsState(
        if (granted) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error,
        label = "root_tint",
    )

    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(80.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (granted) Icons.Outlined.CheckCircle else Icons.Outlined.Error,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(40.dp),
            )
        }

        Text(
            if (granted) "Root Granted" else "Root Not Available",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = tint,
        )

        Text(
            if (granted) {
                "RootCore is active. All features are available."
            } else {
                "The launcher works normally without root.\nRoot features are hidden."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------------------------------------------------------------------------
// Terminal tab
// ---------------------------------------------------------------------------

@Composable
private fun TerminalTab() {
    val scope = rememberCoroutineScope()
    var command by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Text(
                text = output.ifEmpty { "Output will appear here…" },
                modifier = Modifier.padding(12.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                color = if (output.isEmpty()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }

        OutlinedTextField(
            value = command,
            onValueChange = { command = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Shell command") },
            singleLine = true,
            enabled = !running,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    running = true
                    scope.launch {
                        val result = RootCore.execute(command)
                        output = if (result.success) result.output else "ERROR:\n${result.output}"
                        running = false
                    }
                },
                enabled = command.isNotBlank() && !running && RootCore.isRooted,
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Outlined.Terminal, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (running) "Running…" else "Run")
            }

            FilledTonalButton(
                onClick = {
                    output = ""
                    command = ""
                },
                enabled = !running,
            ) {
                Text("Clear")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// File manager tab
// ---------------------------------------------------------------------------

@Composable
private fun FileManagerTab() {
    val scope = rememberCoroutineScope()
    var currentPath by remember { mutableStateOf("/") }
    var files by remember { mutableStateOf<List<RootCore.RootFileInfo>>(emptyList()) }

    LaunchedEffect(currentPath) {
        files = RootCore.listFiles(currentPath)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Text(
            currentPath,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (currentPath != "/") {
                item {
                    FileRow(
                        name = "..",
                        isDirectory = true,
                        size = "",
                        date = "",
                        onClick = {
                            currentPath = File(currentPath).parent ?: "/"
                        },
                    )
                }
            }
            items(files) { f ->
                FileRow(
                    name = f.name,
                    isDirectory = f.isDirectory,
                    size = if (f.isDirectory) "" else f.formattedSize,
                    date = f.formattedDate,
                    onClick = {
                        if (f.isDirectory) currentPath = f.path
                    },
                )
            }
        }
    }
}

@Composable
private fun FileRow(
    name: String,
    isDirectory: Boolean,
    size: String,
    date: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (isDirectory) Icons.Outlined.Folder else Icons.Outlined.Delete,
            contentDescription = null,
            tint = if (isDirectory) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            if (date.isNotEmpty()) {
                Text(
                    date,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (size.isNotEmpty()) {
            Text(
                size,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Device tools tab
// ---------------------------------------------------------------------------

@Composable
private fun DeviceToolsTab() {
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableStateOf("") }

    fun run(block: suspend () -> RootCore.CommandResult) {
        scope.launch {
            val r = block()
            feedback = if (r.success) "✓ ${r.output.take(120)}" else "✗ ${r.output.take(120)}"
        }
    }

    LazyColumn(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            if (feedback.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        feedback,
                        modifier = Modifier.padding(12.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        item { SectionLabel("Mount") }
        item {
            ToolButton("Remount /system RW") { run { RootCore.remountSystemRw() } }
        }
        item {
            ToolButton("Remount /system RO") { run { RootCore.remountSystemRo() } }
        }

        item { SectionLabel("Reboot") }
        item {
            ToolButton("Reboot Normal") { run { RootCore.reboot(RootCore.RebootMode.Normal) } }
        }
        item {
            ToolButton("Reboot Recovery") { run { RootCore.reboot(RootCore.RebootMode.Recovery) } }
        }
        item {
            ToolButton("Reboot Bootloader") { run { RootCore.reboot(RootCore.RebootMode.Bootloader) } }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun ToolButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = RootCore.isRooted,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
    ) {
        Text(label)
    }
}

// ---------------------------------------------------------------------------
// History tab
// ---------------------------------------------------------------------------

@Composable
private fun HistoryTab() {
    val scope = rememberCoroutineScope()
    val records = remember { RootCore.history.reversed() }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.History, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    "Operation History",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            FilledTonalButton(onClick = {
                scope.launch { RootCore.clearHistory() }
            }) { Text("Clear") }
        }

        Spacer(Modifier.height(8.dp))

        if (records.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No operations recorded yet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                items(records) { record ->
                    HistoryRow(record)
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(record: RootCore.OperationRecord) {
    val tint = if (record.success) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error
    Card(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(tint)
                    .align(Alignment.CenterVertically),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        record.command.take(50),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        record.formattedTime,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (record.output.isNotBlank()) {
                    Text(
                        record.output.take(100),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
