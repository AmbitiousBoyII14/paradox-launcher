/*
 * Copyright (C) 2026 Paradox Launcher Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.lawnchair.paradox.vm.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.lawnchair.paradox.vm.ParadoxVmModule
import app.lawnchair.paradox.vm.engine.ParadoxVmEngine
import app.lawnchair.paradox.vm.engine.VmResourcePolicy
import app.lawnchair.paradox.vm.model.GuestAppEntry
import app.lawnchair.paradox.vm.model.RomDownloadState
import app.lawnchair.paradox.vm.model.VmHostCapabilities
import app.lawnchair.paradox.vm.model.VmInstance
import app.lawnchair.paradox.vm.model.VmRomImage
import app.lawnchair.paradox.vm.model.VmRuntimeState
import app.lawnchair.paradox.vm.model.VmStatus
import app.lawnchair.paradox.vm.nativebridge.ParadoxVmJni
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ParadoxVmScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val engine = remember { ParadoxVmModule.engine() }
    val scope = rememberCoroutineScope()

    val capabilities by engine.capabilities.collectAsState()
    val instances by engine.instances.collectAsState()
    val runtimeStates by engine.runtimeStates.collectAsState()
    val roms by engine.romManager.roms.collectAsState()
    val downloads by engine.romManager.downloads.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var activeInstanceId by remember { mutableStateOf<String?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var bannerMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        engine.probeHostCapabilities()
        engine.romManager.refreshCatalog()
    }

    val activeInstance = instances.firstOrNull { it.id == activeInstanceId } ?: instances.firstOrNull()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Paradox Virtual Machines") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            engine.probeHostCapabilities()
                            engine.romManager.refreshCatalog()
                        }
                    }) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Refresh host probe & ROM catalog",
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!bannerMessage.isNullOrBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = bannerMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { bannerMessage = null }) {
                            Text("Dismiss")
                        }
                    }
                }
            }

            val tabs = listOf("Instances", "ROM Images", "Guest Workspace")
            ScrollableTabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = { Text(title) },
                    )
                }
            }

            when (selectedTab) {
                0 -> InstancesTab(
                    engine = engine,
                    capabilities = capabilities,
                    instances = instances,
                    runtimeStates = runtimeStates,
                    hasReadyRom = roms.any { it.isReady },
                    onCreateClick = {
                        if (roms.any { it.isReady }) {
                            showCreateDialog = true
                        } else {
                            bannerMessage = "Download or import a ROM image in the ROM Images tab first."
                            selectedTab = 1
                        }
                    },
                    onOpenWorkspace = { id ->
                        activeInstanceId = id
                        selectedTab = 2
                    },
                    onStatusMessage = { bannerMessage = it },
                )

                1 -> RomImagesTab(
                    engine = engine,
                    roms = roms,
                    downloads = downloads,
                    onStatusMessage = { bannerMessage = it },
                )

                2 -> GuestWorkspaceTab(
                    engine = engine,
                    capabilities = capabilities,
                    instance = activeInstance,
                    runtimeState = activeInstance?.let { runtimeStates[it.id] },
                    onStatusMessage = { bannerMessage = it },
                )
            }
        }
    }

    if (showCreateDialog) {
        CreateInstanceDialog(
            readyRoms = roms.filter { it.isReady },
            capabilities = capabilities,
            onDismiss = { showCreateDialog = false },
            onCreate = { name, rom, ramMb, cpuCores, storageMb, width, height, guestRoot ->
                showCreateDialog = false
                scope.launch {
                    engine.createInstance(
                        name = name,
                        rom = rom,
                        ramMb = ramMb,
                        cpuCores = cpuCores,
                        storageMb = storageMb,
                        displayWidth = width,
                        displayHeight = height,
                        guestRootEnabled = guestRoot,
                    ).onSuccess { created ->
                        activeInstanceId = created.id
                        bannerMessage = "Created instance '${created.name}' (${created.ramMb} MB RAM)."
                    }.onFailure { err ->
                        bannerMessage = "Create failed: ${err.message}"
                    }
                }
            },
        )
    }
}

@Composable
private fun InstancesTab(
    engine: ParadoxVmEngine,
    capabilities: VmHostCapabilities,
    instances: List<VmInstance>,
    runtimeStates: Map<String, VmRuntimeState>,
    hasReadyRom: Boolean,
    onCreateClick: () -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onStatusMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val guidance = remember(capabilities.totalRamMb, capabilities.cpuCores) {
        VmResourcePolicy.guidanceForHost(capabilities.totalRamMb, capabilities.cpuCores)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            HostCapabilitiesCard(
                capabilities = capabilities,
                guidance = guidance,
                onProbe = {
                    scope.launch {
                        engine.probeHostCapabilities()
                    }
                },
                onLaunchVineOs = {
                    if (!engine.launchVineOsCompanion()) {
                        onStatusMessage("Unable to launch VineOS companion app.")
                    }
                },
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Virtual Android Instances (${instances.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Button(onClick = onCreateClick) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (hasReadyRom) "New VM" else "Get ROM")
                }
            }
        }

        if (instances.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "No virtual Android instances created yet",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "1. Open the ROM Images tab to download an official Waydroid ARM64 Android 13 image (or import a local .vrom / .img).\n2. Tap New VM to allocate RAM, CPU, storage, and optional Guest Root.\n3. Boot and manage apps inside the isolated guest.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else {
            items(instances, key = { it.id }) { instance ->
                val state = runtimeStates[instance.id] ?: VmRuntimeState(instance.id)
                InstanceCard(
                    instance = instance,
                    state = state,
                    onStart = {
                        scope.launch {
                            engine.startInstance(instance.id)
                                .onSuccess { onStatusMessage(it.lastMessage) }
                                .onFailure { onStatusMessage(it.message ?: "Boot failed") }
                        }
                    },
                    onStop = {
                        scope.launch {
                            engine.stopInstance(instance.id)
                                .onSuccess { onStatusMessage("Stopped '${instance.name}'") }
                                .onFailure { onStatusMessage(it.message ?: "Stop failed") }
                        }
                    },
                    onOpenWorkspace = { onOpenWorkspace(instance.id) },
                    onReset = {
                        scope.launch {
                            engine.resetInstance(instance.id)
                                .onSuccess { onStatusMessage("Reset guest /data and overlay for '${instance.name}'") }
                                .onFailure { onStatusMessage(it.message ?: "Reset failed") }
                        }
                    },
                    onDelete = {
                        scope.launch {
                            engine.deleteInstance(instance.id)
                                .onSuccess { onStatusMessage("Deleted '${instance.name}'") }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun HostCapabilitiesCard(
    capabilities: VmHostCapabilities,
    guidance: VmResourcePolicy.AllocationGuidance,
    onProbe: () -> Unit,
    onLaunchVineOs: () -> Unit,
) {
    val containerColor = when {
        capabilities.canBootNativeContainer -> MaterialTheme.colorScheme.primaryContainer
        capabilities.probed -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Computer, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Host Virtualization Probe",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(onClick = onProbe) {
                    Text("Probe")
                }
            }

            Text(
                text = capabilities.readinessSummary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )

            if (capabilities.probed) {
                Text(
                    text = buildString {
                        append("Privilege: ${capabilities.privilegeSource} (uid=${capabilities.uid})\n")
                        append("Host: ${capabilities.arch} | Kernel ${capabilities.kernel} | ${capabilities.cpuCores} cores\n")
                        append("RAM: ${capabilities.availRamMb} MB free / ${capabilities.totalRamMb} MB total | AArch32=${capabilities.supportsAarch32}\n")
                        append("Container: unshare=${capabilities.unsharePrivOk}(e=${capabilities.unsharePrivErrno}) mount=${capabilities.mountPrivOk}(e=${capabilities.mountPrivErrno}) loop=${capabilities.loopControlOk}(e=${capabilities.loopErrno})\n")
                        append("Android 15 GKI: binderfs=${capabilities.binderFsOk} overlayfs=${capabilities.overlayFsOk} erofs=${capabilities.erofsOk} cgroupv2=${capabilities.cgroupV2}\n")
                        append("Hypervisor: KVM=${capabilities.kvmExists}(rw=${capabilities.kvmRw}) AVF=${capabilities.avfVmSupported} pKVM=${capabilities.avfProtectedVmSupported} userns=${capabilities.unshareUserNsOk}")
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            } else if (!capabilities.probeError.isNullOrBlank()) {
                Text(
                    text = "Probe error: ${capabilities.probeError}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }

            if (guidance.warningMessage != null) {
                Text(
                    text = guidance.warningMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }

            if (capabilities.vineOsInstalled) {
                FilledTonalButton(onClick = onLaunchVineOs) {
                    Text("Open Installed VineOS Companion (${capabilities.vineOsPackage})")
                }
            }
        }
    }
}

@Composable
private fun InstanceCard(
    instance: VmInstance,
    state: VmRuntimeState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onReset: () -> Unit,
    onDelete: () -> Unit,
) {
    val isActive = state.status == VmStatus.RUNNING || state.status == VmStatus.BOOTING

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = instance.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${instance.romDisplayName} • ${instance.ramMb} MB RAM • ${instance.cpuCores} CPU • ${instance.displayWidth}×${instance.displayHeight}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = state.status.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = when (state.status) {
                        VmStatus.RUNNING -> MaterialTheme.colorScheme.primary
                        VmStatus.BOOTING -> MaterialTheme.colorScheme.tertiary
                        VmStatus.ERROR -> MaterialTheme.colorScheme.error
                        VmStatus.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            Text(
                text = buildString {
                    append("Guest Root: ${if (instance.guestRootEnabled) "ENABLED (guest container only)" else "Disabled"}")
                    if (state.initPid > 0) {
                        append(" | PID ${state.initPid} | RSS ${state.rssKb / 1024} MB")
                    }
                    if (state.lastMessage.isNotBlank()) {
                        append("\n${state.lastMessage}")
                    }
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isActive) {
                    Button(onClick = onStart) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Boot")
                    }
                } else {
                    FilledTonalButton(onClick = onStop) {
                        Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                }
                OutlinedButton(onClick = onOpenWorkspace) {
                    Text("Manage")
                }
                IconButton(onClick = onReset) {
                    Icon(Icons.Outlined.RestartAlt, contentDescription = "Reset guest data")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Delete instance")
                }
            }
        }
    }
}

@Composable
private fun RomImagesTab(
    engine: ParadoxVmEngine,
    roms: List<VmRomImage>,
    downloads: Map<String, RomDownloadState>,
    onStatusMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                onStatusMessage("Importing ROM image into Paradox VM storage…")
                engine.romManager.importLocalImage(uri)
                    .onSuccess { imported ->
                        onStatusMessage("Imported '${imported.displayName}' (${imported.systemSizeBytes / (1024 * 1024)} MB).")
                    }
                    .onFailure { err ->
                        onStatusMessage("ROM import failed: ${err.message}")
                    }
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Android Guest ROM Images",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Download verified ARM64 Waydroid LineageOS 20 (Android 13) container images (VANILLA recommended for 4 GB RAM devices) or import a local .vrom / .zip / .img.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Import .vrom / .img")
                        }
                        OutlinedButton(onClick = {
                            scope.launch {
                                engine.romManager.refreshCatalog()
                                    .onSuccess { onStatusMessage("Refreshed Waydroid ARM64 OTA catalog (${it.size} ROMs).") }
                                    .onFailure { onStatusMessage("Catalog refresh failed: ${it.message}") }
                            }
                        }) {
                            Text("Refresh OTA")
                        }
                    }
                }
            }
        }

        items(roms, key = { it.id }) { rom ->
            val dl = downloads[rom.id]
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = rom.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val totalMb = (rom.systemSizeBytes + rom.vendorSizeBytes) / (1024 * 1024)
                    Text(
                        text = "${rom.variant} • ${rom.arch} • ${totalMb} MB • ${rom.sourceLabel}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (rom.systemSha256.isNotBlank()) {
                        Text(
                            text = "SHA-256: ${rom.systemSha256.take(24)}…",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }

                    if (dl != null) {
                        Text(
                            text = dl.error ?: "${dl.stage} (${(dl.fraction * 100).toInt()}%)",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (dl.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        if (dl.inProgress) {
                            LinearProgressIndicator(
                                progress = { dl.fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (rom.isReady) {
                            Text(
                                text = "Ready on device",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                            Spacer(Modifier.weight(1f))
                            OutlinedButton(onClick = {
                                scope.launch {
                                    engine.romManager.deleteRomFiles(rom)
                                    onStatusMessage("Removed ROM files for '${rom.displayName}'.")
                                }
                            }) {
                                Text("Remove")
                            }
                        } else if (rom.systemUrl.isNotBlank()) {
                            Button(
                                enabled = dl?.inProgress != true,
                                onClick = {
                                    scope.launch {
                                        engine.romManager.downloadWaydroidRom(rom)
                                            .onSuccess { onStatusMessage("Downloaded & verified '${it.displayName}'.") }
                                            .onFailure { onStatusMessage("Download failed: ${it.message}") }
                                    }
                                },
                            ) {
                                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download & Verify")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuestWorkspaceTab(
    engine: ParadoxVmEngine,
    capabilities: VmHostCapabilities,
    instance: VmInstance?,
    runtimeState: VmRuntimeState?,
    onStatusMessage: (String) -> Unit,
) {
    if (instance == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Create or select a VM instance from the Instances tab first.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }

    val scope = rememberCoroutineScope()
    val state = runtimeState ?: VmRuntimeState(instance.id)
    val isRunning = state.status == VmStatus.RUNNING

    var subTab by remember { mutableIntStateOf(0) }
    var guestApps by remember(instance.id) { mutableStateOf<List<GuestAppEntry>>(emptyList()) }
    var shellInput by remember { mutableStateOf("id && uname -a && getprop ro.build.version.release") }
    var shellOutput by remember(instance.id) { mutableStateOf("") }
    var diagnosticsText by remember(instance.id) { mutableStateOf("") }

    val apkPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                onStatusMessage("Installing APK inside guest '${instance.name}'…")
                val res = engine.installApkFromUri(instance.id, uri)
                shellOutput = res.combinedOutput.ifBlank {
                    if (res.isSuccess) "APK installed successfully" else "Install exited with ${res.exitCode}"
                }
                if (res.isSuccess) {
                    guestApps = engine.listGuestApps(instance.id)
                    onStatusMessage("APK installed inside guest '${instance.name}'.")
                } else {
                    onStatusMessage("Guest APK install failed: ${res.combinedOutput}")
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = instance.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${state.status} • Guest Root: ${if (instance.guestRootEnabled) "ON" else "OFF"}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!isRunning) {
                Button(onClick = {
                    scope.launch {
                        engine.startInstance(instance.id)
                            .onSuccess { onStatusMessage(it.lastMessage) }
                            .onFailure { onStatusMessage(it.message ?: "Boot failed") }
                    }
                }) {
                    Text("Boot")
                }
            } else {
                FilledTonalButton(onClick = {
                    scope.launch { engine.stopInstance(instance.id) }
                }) {
                    Text("Stop")
                }
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val sections = listOf(
                Triple(0, "Display & Log", Icons.Outlined.Computer),
                Triple(1, "Guest Apps", Icons.Outlined.Apps),
                Triple(2, "Guest Shell", Icons.Outlined.Terminal),
                Triple(3, "Settings", Icons.Outlined.Settings),
            )
            items(sections) { (idx, label, icon) ->
                FilterChip(
                    selected = subTab == idx,
                    onClick = { subTab = idx },
                    label = { Text(label) },
                    leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) },
                )
            }
        }

        when (subTab) {
            0 -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GuestSurfaceViewport(
                        instance = instance,
                        fbPath = engine.framebufferPath(instance),
                        isRunning = isRunning,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = isRunning,
                            onClick = { scope.launch { engine.execInGuest(instance.id, "input keyevent 4") } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Back")
                        }
                        OutlinedButton(
                            enabled = isRunning,
                            onClick = { scope.launch { engine.execInGuest(instance.id, "input keyevent 3") } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Home")
                        }
                        OutlinedButton(
                            enabled = isRunning,
                            onClick = { scope.launch { engine.execInGuest(instance.id, "input keyevent 187") } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Recents")
                        }
                    }

                    OutlinedButton(onClick = {
                        scope.launch { diagnosticsText = engine.getDiagnostics(instance.id) }
                    }) {
                        Text("Load Live Diagnostics & Boot Log")
                    }

                    val logDisplay = diagnosticsText.ifBlank { state.bootLogTail.ifBlank { state.lastMessage } }
                    if (logDisplay.isNotBlank()) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            Text(
                                text = logDisplay,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }

            1 -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = isRunning,
                            onClick = { apkPicker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                        ) {
                            Text("Install APK in Guest")
                        }
                        OutlinedButton(
                            enabled = isRunning,
                            onClick = {
                                scope.launch {
                                    guestApps = engine.listGuestApps(instance.id)
                                }
                            },
                        ) {
                            Text("Refresh Apps")
                        }
                    }
                    if (!isRunning) {
                        Text(
                            text = "Boot the guest instance first to install, list, and launch isolated guest APKs.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(guestApps, key = { it.packageName }) { app ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(app.label, fontWeight = FontWeight.Medium)
                                        Text(app.packageName, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        FilledTonalButton(onClick = {
                                            scope.launch {
                                                val r = engine.launchGuestApp(instance.id, app.packageName)
                                                onStatusMessage(r.combinedOutput.ifBlank { "Launched ${app.packageName}" })
                                            }
                                        }) {
                                            Text("Run")
                                        }
                                        IconButton(onClick = {
                                            scope.launch {
                                                engine.uninstallGuestApp(instance.id, app.packageName)
                                                guestApps = engine.listGuestApps(instance.id)
                                            }
                                        }) {
                                            Icon(Icons.Outlined.Delete, contentDescription = "Uninstall")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            2 -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = shellInput,
                        onValueChange = { shellInput = it },
                        label = { Text("Command inside guest container (setns)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = isRunning,
                            onClick = {
                                scope.launch {
                                    val r = engine.execInGuest(instance.id, shellInput)
                                    shellOutput = "[exit=${r.exitCode}]\n${r.combinedOutput}"
                                }
                            },
                        ) {
                            Text("Execute")
                        }
                        if (instance.guestRootEnabled) {
                            OutlinedButton(
                                enabled = isRunning,
                                onClick = {
                                    scope.launch {
                                        val r = engine.execInGuest(instance.id, "su -c 'id; cat /system/paradox_guest_root.prop'")
                                        shellOutput = "[guest-su exit=${r.exitCode}]\n${r.combinedOutput}"
                                    }
                                },
                            ) {
                                Text("Test Guest Root")
                            }
                        }
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        Text(
                            text = shellOutput.ifBlank { "Output from guest namespace commands appears here." },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }

            3 -> {
                InstanceSettingsPanel(
                    instance = instance,
                    capabilities = capabilities,
                    isRunning = isRunning,
                    onSave = { name, ram, cpu, storage, w, h, guestRoot ->
                        scope.launch {
                            engine.updateInstanceConfig(
                                instanceId = instance.id,
                                name = name,
                                ramMb = ram,
                                cpuCores = cpu,
                                storageMb = storage,
                                displayWidth = w,
                                displayHeight = h,
                                guestRootEnabled = guestRoot,
                            ).onSuccess {
                                onStatusMessage("Updated instance settings for '${it.name}'.")
                            }.onFailure { err ->
                                onStatusMessage(err.message ?: "Update failed")
                            }
                        }
                    },
                    onReset = {
                        scope.launch {
                            engine.resetInstance(instance.id)
                                .onSuccess { onStatusMessage("Guest /data and overlay reset cleanly.") }
                                .onFailure { onStatusMessage(it.message ?: "Reset failed") }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun GuestSurfaceViewport(
    instance: VmInstance,
    fbPath: String,
    isRunning: Boolean,
) {
    DisposableEffect(instance.id, isRunning) {
        onDispose {
            ParadoxVmJni.detachSurface(instance.id)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(instance.displayWidth.toFloat() / instance.displayHeight.toFloat())
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (isRunning) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) {
                                    ParadoxVmJni.attachSurface(
                                        instanceId = instance.id,
                                        fbPath = fbPath,
                                        width = instance.displayWidth,
                                        height = instance.displayHeight,
                                        surface = holder.surface,
                                    )
                                }

                                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                    ParadoxVmJni.detachSurface(instance.id)
                                }
                            },
                        )
                    }
                },
            )
        } else {
            Text(
                text = "Instance stopped — tap Boot to launch Android guest",
                color = Color.LightGray,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun InstanceSettingsPanel(
    instance: VmInstance,
    capabilities: VmHostCapabilities,
    isRunning: Boolean,
    onSave: (String, Int, Int, Int, Int, Int, Boolean) -> Unit,
    onReset: () -> Unit,
) {
    val guidance = remember(capabilities.totalRamMb, capabilities.cpuCores) {
        VmResourcePolicy.guidanceForHost(capabilities.totalRamMb, capabilities.cpuCores)
    }

    var name by remember(instance.id) { mutableStateOf(instance.name) }
    var ramMb by remember(instance.id) { mutableIntStateOf(instance.ramMb) }
    var cpuCores by remember(instance.id) { mutableIntStateOf(instance.cpuCores) }
    var storageMb by remember(instance.id) { mutableIntStateOf(instance.storageMb) }
    var use1080p by remember(instance.id) { mutableStateOf(instance.displayWidth >= 1080) }
    var guestRoot by remember(instance.id) { mutableStateOf(instance.guestRootEnabled) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (isRunning) {
            Text(
                text = "Stop the instance first to apply hardware or guest root changes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Instance Name") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isRunning,
            singleLine = true,
        )

        Text("Guest RAM Cap: $ramMb MB (max safe: ${guidance.maxSafeRamMb} MB)", style = MaterialTheme.typography.labelLarge)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val ramOptions = listOf(512, 768, 1024, 1536, 2048, 3072).filter { it <= guidance.maxSafeRamMb.coerceAtLeast(1024) }
            items(ramOptions) { mb ->
                FilterChip(
                    selected = ramMb == mb,
                    enabled = !isRunning,
                    onClick = { ramMb = mb },
                    label = { Text("$mb MB") },
                )
            }
        }

        Text("Guest CPU Cores: $cpuCores (host max: ${guidance.maxCpuCores})", style = MaterialTheme.typography.labelLarge)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items((1..guidance.maxCpuCores.coerceAtMost(8)).toList()) { c ->
                FilterChip(
                    selected = cpuCores == c,
                    enabled = !isRunning,
                    onClick = { cpuCores = c },
                    label = { Text("$c") },
                )
            }
        }

        Text("Guest Storage Quota: ${storageMb / 1024} GB", style = MaterialTheme.typography.labelLarge)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf(2048, 4096, 8192, 16384)) { mb ->
                FilterChip(
                    selected = storageMb == mb,
                    enabled = !isRunning,
                    onClick = { storageMb = mb },
                    label = { Text("${mb / 1024} GB") },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("1080×1920 Display (720×1280 recommended on 4 GB RAM)", style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = use1080p, enabled = !isRunning, onCheckedChange = { use1080p = it })
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Guest Root (Container Overlay Only)", fontWeight = FontWeight.Medium)
                Text(
                    text = "Installs su inside this guest container's overlay only. Does not modify or root the host device.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = guestRoot, enabled = !isRunning, onCheckedChange = { guestRoot = it })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !isRunning,
                onClick = {
                    val w = if (use1080p) 1080 else 720
                    val h = if (use1080p) 1920 else 1280
                    onSave(name, ramMb, cpuCores, storageMb, w, h, guestRoot)
                },
            ) {
                Text("Save Settings")
            }
            OutlinedButton(onClick = onReset) {
                Text("Reset Guest Data")
            }
        }
    }
}

@Composable
private fun CreateInstanceDialog(
    readyRoms: List<VmRomImage>,
    capabilities: VmHostCapabilities,
    onDismiss: () -> Unit,
    onCreate: (String, VmRomImage, Int, Int, Int, Int, Int, Boolean) -> Unit,
) {
    val guidance = remember(capabilities.totalRamMb, capabilities.cpuCores) {
        VmResourcePolicy.guidanceForHost(capabilities.totalRamMb, capabilities.cpuCores)
    }
    var selectedRom by remember { mutableStateOf(readyRoms.firstOrNull()) }
    var name by remember { mutableStateOf(selectedRom?.displayName ?: "Android Guest") }
    var ramMb by remember { mutableIntStateOf(guidance.recommendedRamMb) }
    var cpuCores by remember { mutableIntStateOf(guidance.recommendedCpuCores) }
    var storageMb by remember { mutableIntStateOf(4096) }
    var guestRoot by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Virtual Android Instance") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Instance Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("ROM Image", style = MaterialTheme.typography.labelLarge)
                readyRoms.forEach { rom ->
                    FilterChip(
                        selected = selectedRom?.id == rom.id,
                        onClick = {
                            selectedRom = rom
                            if (name.isBlank()) name = rom.displayName
                        },
                        label = { Text(rom.displayName) },
                    )
                }
                Text("RAM: $ramMb MB (Safe max: ${guidance.maxSafeRamMb} MB)", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val opts = listOf(512, 768, 1024, 1536, 2048).filter { it <= guidance.maxSafeRamMb.coerceAtLeast(1024) }
                    items(opts) { mb ->
                        FilterChip(
                            selected = ramMb == mb,
                            onClick = { ramMb = mb },
                            label = { Text("${mb}MB") },
                        )
                    }
                }
                Text("CPU Cores: $cpuCores", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items((1..guidance.maxCpuCores.coerceAtMost(4)).toList()) { c ->
                        FilterChip(
                            selected = cpuCores == c,
                            onClick = { cpuCores = c },
                            label = { Text("$c") },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Enable Guest Root", fontWeight = FontWeight.Medium)
                        Text(
                            text = "Guest overlay only (distinct from host root)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = guestRoot, onCheckedChange = { guestRoot = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedRom != null && name.isNotBlank(),
                onClick = {
                    val rom = selectedRom ?: return@Button
                    onCreate(
                        name,
                        rom,
                        ramMb,
                        cpuCores,
                        storageMb,
                        guidance.recommendedWidth,
                        guidance.recommendedHeight,
                        guestRoot,
                    )
                },
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
