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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Error
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
 * Material You / Pixel-style UI supporting:
 *  - Real Root (uid 0 via libsu / Magisk / KernelSU / APatch / VMOS / VPhoneOS)
 *  - Shizuku Privileged Shell (uid 2000 via Android Wireless Debugging, no root needed)
 *  - Standard Shell fallback (uid 10xxx)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootCoreScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val privilegeMode by RootCore.privilegeMode.collectAsState()
    val diagnostics by RootCore.diagnostics.collectAsState()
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
                    0 -> StatusTab(privilegeMode, diagnostics)
                    1 -> TerminalTab(privilegeMode)
                    2 -> FileManagerTab(privilegeMode)
                    3 -> DeviceToolsTab(privilegeMode)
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
private fun StatusTab(
    privilegeMode: RootCore.PrivilegeMode,
    diagnostics: RootCore.Diagnostics,
) {
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var actionFeedback by remember { mutableStateOf("") }

    val targetTint = when (privilegeMode) {
        RootCore.PrivilegeMode.Root -> Color(0xFF4CAF50)
        RootCore.PrivilegeMode.ShizukuAdb -> MaterialTheme.colorScheme.primary
        RootCore.PrivilegeMode.Checking -> MaterialTheme.colorScheme.secondary
        RootCore.PrivilegeMode.StandardShell -> MaterialTheme.colorScheme.error
    }
    val tint by animateColorAsState(targetTint, label = "root_tint")

    val headline = when (privilegeMode) {
        RootCore.PrivilegeMode.Checking -> "Probing Privileges…"
        RootCore.PrivilegeMode.Root -> "Root Granted (uid 0)"
        RootCore.PrivilegeMode.ShizukuAdb -> "Shizuku ADB Active (uid ${diagnostics.activeUid})"
        RootCore.PrivilegeMode.StandardShell -> "Standard Shell (uid ${diagnostics.activeUid})"
    }

    val summary = when (privilegeMode) {
        RootCore.PrivilegeMode.Checking -> "Testing su binary and Shizuku binder…"
        RootCore.PrivilegeMode.Root -> "Full RootCore features are active (su, SuFile, system mount, reboot, pm/am tools)."
        RootCore.PrivilegeMode.ShizukuAdb -> "Non-root privileged mode active via Shizuku. Terminal, pm/am package tools, and File Manager are enabled."
        RootCore.PrivilegeMode.StandardShell -> "No root (su) or Shizuku detected on this environment. Terminal and File Manager still run in standard user mode."
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (privilegeMode == RootCore.PrivilegeMode.Root || privilegeMode == RootCore.PrivilegeMode.ShizukuAdb) {
                    Icons.Outlined.CheckCircle
                } else {
                    Icons.Outlined.Error
                },
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(36.dp),
            )
        }

        Text(
            headline,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = tint,
        )

        Text(
            summary,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    refreshing = true
                    actionFeedback = "Requesting root shell (su)…"
                    scope.launch {
                        RootCore.refreshPrivilege(forceResetShell = true)
                        actionFeedback = RootCore.diagnostics.value.lastNote
                        refreshing = false
                    }
                },
                enabled = !refreshing,
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (refreshing) "Checking…" else "Request Root")
            }

            OutlinedButton(
                onClick = {
                    actionFeedback = RootCore.requestShizukuPermission()
                },
                enabled = !refreshing,
                modifier = Modifier.weight(1f),
            ) {
                Text("Grant Shizuku")
            }
        }

        if (actionFeedback.isNotBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
            ) {
                Text(
                    text = actionFeedback,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Diagnostics",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Active UID: ${diagnostics.activeUid}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                Text(
                    text = "Detected su binaries: ${
                        if (diagnostics.detectedSuPaths.isEmpty()) "none" else diagnostics.detectedSuPaths.joinToString(", ")
                    }",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                Text(
                    text = "Shizuku binder: ${if (diagnostics.shizukuRunning) "running" else "not running"} (granted: ${diagnostics.shizukuPermissionGranted})",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                if (diagnostics.lastNote.isNotBlank()) {
                    Text(
                        text = "Status: ${diagnostics.lastNote}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (privilegeMode == RootCore.PrivilegeMode.StandardShell) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "How to enable privileges",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "• Rooted device or VM (Magisk, KernelSU, APatch, VMOS, VPhoneOS): enable root for Paradox Launcher in your root manager, then tap Request Root.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "• Non-rooted Android 15: install Shizuku, start it with Wireless Debugging, then tap Grant Shizuku for privileged ADB shell & package tools.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Terminal tab
// ---------------------------------------------------------------------------

@Composable
private fun TerminalTab(privilegeMode: RootCore.PrivilegeMode) {
    val scope = rememberCoroutineScope()
    var command by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }

    val modeBanner = when (privilegeMode) {
        RootCore.PrivilegeMode.Root -> "Mode: root (uid 0)"
        RootCore.PrivilegeMode.ShizukuAdb -> "Mode: Shizuku ADB shell (uid 2000)"
        RootCore.PrivilegeMode.Checking -> "Mode: checking…"
        RootCore.PrivilegeMode.StandardShell -> "Mode: standard shell (non-root)"
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = modeBanner,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )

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
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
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
            label = { Text("Shell command (e.g. id, pm list packages)") },
            singleLine = true,
            enabled = !running,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    running = true
                    scope.launch {
                        val result = RootCore.execute(command)
                        output = if (result.success) {
                            result.output.ifEmpty { "(exit 0, no output)" }
                        } else {
                            "ERROR:\n${result.output}"
                        }
                        running = false
                    }
                },
                enabled = command.isNotBlank() && !running,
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
private fun FileManagerTab(privilegeMode: RootCore.PrivilegeMode) {
    val defaultPath = if (privilegeMode == RootCore.PrivilegeMode.StandardShell) "/sdcard" else "/"
    var currentPath by remember(defaultPath) { mutableStateOf(defaultPath) }
    var files by remember { mutableStateOf<List<RootCore.RootFileInfo>>(emptyList()) }

    LaunchedEffect(currentPath, privilegeMode) {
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

        if (files.isEmpty() && currentPath == "/") {
            Text(
                text = "Directory not readable without Root or Shizuku. Try /sdcard or enable Root/Shizuku in Status.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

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
private fun DeviceToolsTab(privilegeMode: RootCore.PrivilegeMode) {
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableStateOf("") }
    var targetPackage by remember { mutableStateOf("") }
    val isRoot = privilegeMode == RootCore.PrivilegeMode.Root
    val hasPrivileged = isRoot || privilegeMode == RootCore.PrivilegeMode.ShizukuAdb

    fun run(block: suspend () -> RootCore.CommandResult) {
        scope.launch {
            val r = block()
            feedback = if (r.success) {
                "✓ ${r.output.ifBlank { "Success" }.take(200)}"
            } else {
                "✗ ${r.output.ifBlank { "Failed" }.take(200)}"
            }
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

        item { SectionLabel("Package Tools (Root or Shizuku)") }
        item {
            OutlinedTextField(
                value = targetPackage,
                onValueChange = { targetPackage = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Package name (e.g. com.example.app)") },
                singleLine = true,
            )
        }
        item {
            ToolButton(
                label = "Force Stop Package",
                enabled = hasPrivileged && targetPackage.isNotBlank(),
            ) { run { RootCore.forceStop(targetPackage.trim()) } }
        }
        item {
            ToolButton(
                label = "Clear Package Data",
                enabled = hasPrivileged && targetPackage.isNotBlank(),
            ) { run { RootCore.clearPackageData(targetPackage.trim()) } }
        }

        item { SectionLabel("Mount (Root Only)") }
        item {
            ToolButton("Remount /system RW", enabled = isRoot) { run { RootCore.remountSystemRw() } }
        }
        item {
            ToolButton("Remount /system RO", enabled = isRoot) { run { RootCore.remountSystemRo() } }
        }

        item { SectionLabel("Reboot (Root Only)") }
        item {
            ToolButton("Reboot Normal", enabled = isRoot) { run { RootCore.reboot(RootCore.RebootMode.Normal) } }
        }
        item {
            ToolButton("Reboot Recovery", enabled = isRoot) { run { RootCore.reboot(RootCore.RebootMode.Recovery) } }
        }
        item {
            ToolButton("Reboot Bootloader", enabled = isRoot) { run { RootCore.reboot(RootCore.RebootMode.Bootloader) } }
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
private fun ToolButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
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
    val rawRecords by RootCore.historyFlow.collectAsState()
    val records = rawRecords.reversed()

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
            FilledTonalButton(onClick = { RootCore.clearHistory() }) {
                Text("Clear")
            }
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
