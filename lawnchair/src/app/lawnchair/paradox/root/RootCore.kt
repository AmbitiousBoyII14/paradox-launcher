package app.lawnchair.paradox.root

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import com.android.launcher3.BuildConfig
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.topjohnwu.superuser.io.SuFileOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Paradox Launcher — RootCore
 *
 * Multi-tier privilege engine:
 *  1. Real Root (uid 0) via libsu 6.x — invokes Shell.getShell() directly and
 *     probes common Magisk/KernelSU/APatch/VMOS/VPhoneOS su binary paths.
 *  2. Shizuku (uid 2000 ADB shell, or uid 0 root) — works on non-rooted
 *     Android 15 devices via Wireless Debugging.
 *  3. Local Standard Shell (uid 10xxx) — honest unprivileged fallback so
 *     Terminal and File Manager remain usable without faking root.
 */
object RootCore {

    private const val SHIZUKU_PERMISSION_REQUEST_CODE = 0x5052

    private val candidateSuPaths = listOf(
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/system/sbin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/debug_ramdisk/su",
    )

    // --- State ------------------------------------------------------------------

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeRootShell: Shell? = null

    @Volatile
    private var shizukuShellService: IParadoxShellService? = null

    @Volatile
    private var shizukuListenersRegistered = false

    private val _rootState = MutableStateFlow(RootState.Unknown)
    val rootState: StateFlow<RootState> = _rootState

    private val _privilegeMode = MutableStateFlow(PrivilegeMode.Checking)
    val privilegeMode: StateFlow<PrivilegeMode> = _privilegeMode

    private val _diagnostics = MutableStateFlow(Diagnostics())
    val diagnostics: StateFlow<Diagnostics> = _diagnostics

    val isRooted: Boolean
        get() = _rootState.value == RootState.Granted

    val isShizukuActive: Boolean
        get() = _privilegeMode.value == PrivilegeMode.ShizukuAdb || shizukuShellService != null

    val hasPrivilegedShell: Boolean
        get() = isRooted || isShizukuActive

    // Operation history ring buffer (max 200 entries)
    private val _history = ArrayDeque<OperationRecord>(200)
    private val _historyFlow = MutableStateFlow<List<OperationRecord>>(emptyList())

    val history: List<OperationRecord>
        get() = synchronized(_history) { _history.toList() }

    val historyFlow: StateFlow<List<OperationRecord>> = _historyFlow

    private val shizukuServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val bound = if (service != null && service.pingBinder()) {
                IParadoxShellService.Stub.asInterface(service)
            } else {
                null
            }
            shizukuShellService = bound
            val remoteUid = runCatching { bound?.uid }.getOrNull() ?: runCatching { Shizuku.getUid() }.getOrNull()
            updateStateFromShizuku(bound != null, remoteUid)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shizukuShellService = null
            if (!isRooted) {
                _privilegeMode.value = PrivilegeMode.StandardShell
            }
            refreshDiagnosticsSnapshot(lastNote = "Shizuku service disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (granted) {
            bindShizukuService()
        }
        refreshDiagnosticsSnapshot(
            lastNote = if (granted) "Shizuku binder connected" else "Shizuku running (permission needed)",
        )
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shizukuShellService = null
        if (!isRooted) {
            _privilegeMode.value = PrivilegeMode.StandardShell
        }
        refreshDiagnosticsSnapshot(lastNote = "Shizuku binder disconnected")
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
                refreshDiagnosticsSnapshot(lastNote = "Shizuku permission granted")
            } else {
                refreshDiagnosticsSnapshot(lastNote = "Shizuku permission denied")
            }
        }
    }

    // --- Initialisation ---------------------------------------------------------

    /**
     * Attach the application context once at startup so Shizuku listeners and
     * libsu default builder are registered before any shell is created.
     */
    fun attachContext(context: Context) {
        appContext = context.applicationContext
        runCatching {
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_REDIRECT_STDERR)
                    .setTimeout(10),
            )
        }
        if (!shizukuListenersRegistered) {
            shizukuListenersRegistered = true
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }
        }
    }

    /**
     * Call once at launcher startup (non-blocking; runs on [Dispatchers.IO]).
     * Safe to call even when neither root nor Shizuku is available.
     */
    suspend fun initialise() {
        refreshPrivilege(forceResetShell = false)
    }

    /**
     * Probe and acquire the highest available privilege tier:
     *   1. Real root via libsu Shell.getShell() + custom su binary path fallback
     *   2. Shizuku UserService (uid 2000 ADB shell or uid 0 root)
     *   3. Local standard shell fallback (uid 10xxx)
     *
     * Note: In libsu 6.0.0, Shell.rootAccess() returns false before Shell.getShell()
     * has ever been opened because Utils.isAppGrantedRoot() returns null when su is
     * present but untested. Calling Shell.getShell() actually invokes su and prompts
     * the root manager (Magisk / KernelSU / APatch / VMOS / VPhoneOS).
     */
    suspend fun refreshPrivilege(forceResetShell: Boolean = true) = withContext(Dispatchers.IO) {
        _privilegeMode.value = PrivilegeMode.Checking

        runCatching {
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_REDIRECT_STDERR)
                    .setTimeout(10),
            )
        }

        if (forceResetShell) {
            runCatching {
                val cached = Shell.getCachedShell()
                if (cached != null && !cached.isRoot) {
                    cached.close()
                }
            }
            runCatching {
                val custom = activeRootShell
                if (custom != null && !custom.isRoot) {
                    custom.close()
                    activeRootShell = null
                }
            }
        }

        val detectedSu = findSuBinaries()
        var acquiredShell: Shell? = null
        var lastError: String? = null

        // Step 1: Ask libsu's main shell (triggers su prompt on rooted devices & VMs).
        val mainShell = runCatching { Shell.getShell() }
            .onFailure { lastError = it.message ?: it.javaClass.simpleName }
            .getOrNull()

        if (mainShell != null && mainShell.isRoot) {
            acquiredShell = mainShell
        } else {
            // Step 2: Try explicit su binary paths (KernelSU, APatch, VMOS, VPhoneOS, etc.).
            for (suPath in detectedSu) {
                val custom = runCatching {
                    Shell.Builder.create()
                        .setFlags(Shell.FLAG_REDIRECT_STDERR)
                        .setTimeout(10)
                        .build(suPath)
                }.onFailure {
                    lastError = it.message ?: it.javaClass.simpleName
                }.getOrNull()

                if (custom != null && custom.isRoot) {
                    acquiredShell = custom
                    break
                } else {
                    runCatching { custom?.close() }
                }
            }
        }

        if (acquiredShell != null && acquiredShell.isRoot) {
            activeRootShell = acquiredShell
            _rootState.value = RootState.Granted
            _privilegeMode.value = PrivilegeMode.Root
            refreshDiagnosticsSnapshot(
                detectedSu = detectedSu,
                activeUid = 0,
                shellStatus = acquiredShell.status,
                lastNote = "Root shell active (uid 0)",
            )
            return@withContext
        }

        // Step 3: Check Shizuku (works on stock non-rooted Android 15 via Wireless Debugging).
        val shizukuRunning = isShizukuBinderAlive()
        val shizukuGranted = shizukuRunning && isShizukuPermissionGranted()
        if (shizukuGranted) {
            bindShizukuService()
            val shizukuUid = runCatching { Shizuku.getUid() }.getOrNull() ?: 2000
            if (shizukuUid == 0) {
                _rootState.value = RootState.Granted
                _privilegeMode.value = PrivilegeMode.Root
                refreshDiagnosticsSnapshot(
                    detectedSu = detectedSu,
                    activeUid = 0,
                    shellStatus = mainShell?.status ?: Shell.UNKNOWN,
                    lastNote = "Shizuku root active (uid 0)",
                )
            } else {
                _rootState.value = RootState.Denied
                _privilegeMode.value = PrivilegeMode.ShizukuAdb
                refreshDiagnosticsSnapshot(
                    detectedSu = detectedSu,
                    activeUid = shizukuUid,
                    shellStatus = mainShell?.status ?: Shell.UNKNOWN,
                    lastNote = "Shizuku ADB shell active (uid $shizukuUid)",
                )
            }
            return@withContext
        }

        // Step 4: Honest unprivileged fallback (no root, no Shizuku).
        _rootState.value = RootState.Denied
        _privilegeMode.value = PrivilegeMode.StandardShell
        val note = when {
            detectedSu.isNotEmpty() -> "su found (${detectedSu.first()}), but root access was denied or rejected"
            shizukuRunning -> "No su binary found; Shizuku is running — tap 'Grant Shizuku'"
            lastError != null -> "No su binary found ($lastError)"
            else -> "No su binary found on this device. Install inside a rooted environment/VM or enable Shizuku."
        }
        refreshDiagnosticsSnapshot(
            detectedSu = detectedSu,
            activeUid = Process.myUid(),
            shellStatus = mainShell?.status ?: Shell.UNKNOWN,
            lastNote = note,
        )
    }

    /**
     * Request Shizuku permission from the user (no root required; uses Wireless Debugging).
     * Returns a short status message for UI feedback.
     */
    fun requestShizukuPermission(): String {
        if (!isShizukuBinderAlive()) {
            return "Shizuku is not running. Install & start Shizuku via Wireless Debugging first."
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            return "Shizuku v11+ is required."
        }
        if (isShizukuPermissionGranted()) {
            bindShizukuService()
            return "Shizuku permission already granted; binding shell service."
        }
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            "Requested Shizuku permission."
        }.getOrElse { t ->
            "Failed to request Shizuku permission: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    // --- Command execution -------------------------------------------------------

    /**
     * Execute a shell command using the highest available backend:
     *   Root (libsu) -> Shizuku UserService (uid 2000/0) -> Local standard sh (uid 10xxx).
     */
    suspend fun execute(command: String): CommandResult = withContext(Dispatchers.IO) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return@withContext CommandResult.failure("Empty command", command)
        }

        // Tier 1: Real root shell (libsu)
        val rootShell = activeRootShell?.takeIf { it.isRoot && it.isAlive }
            ?: Shell.getCachedShell()?.takeIf { it.isRoot && it.isAlive }
        if (rootShell != null) {
            val result = rootShell.newJob().add(trimmed).exec()
            val output = result.out.joinToString("\n")
            return@withContext recordAndReturn(trimmed, result.isSuccess, output)
        }

        // Tier 2: Shizuku UserService (uid 2000 ADB or uid 0 root)
        val shizukuService = shizukuShellService
        if (shizukuService != null) {
            val pair = runCatching { shizukuService.execCommand(trimmed) }.getOrNull()
            if (pair != null && pair.size >= 2) {
                val ok = pair[0] == "0"
                return@withContext recordAndReturn(trimmed, ok, pair[1])
            }
        }

        // Tier 3: Standard unprivileged shell (honest uid 10xxx fallback)
        val localResult = runLocalCommand(trimmed)
        recordAndReturn(trimmed, localResult.first, localResult.second)
    }

    /**
     * Execute multiple commands in sequence, stopping on first failure if [stopOnError].
     */
    suspend fun executeAll(
        commands: List<String>,
        stopOnError: Boolean = false,
    ): List<CommandResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<CommandResult>()
        for (cmd in commands) {
            val r = execute(cmd)
            results.add(r)
            if (stopOnError && !r.success) break
        }
        results
    }

    // --- File manager -----------------------------------------------------------

    /** List files in [path] using Root (SuFile), Shizuku, or standard File fallback. */
    suspend fun listFiles(path: String): List<RootFileInfo> = withContext(Dispatchers.IO) {
        val rootShell = activeRootShell?.takeIf { it.isRoot && it.isAlive }
            ?: Shell.getCachedShell()?.takeIf { it.isRoot && it.isAlive }

        if (rootShell != null) {
            val dir = SuFile(path).apply { shell = rootShell }
            val listed = dir.listFiles()?.map { f ->
                RootFileInfo(
                    name = f.name,
                    path = f.absolutePath,
                    isDirectory = f.isDirectory,
                    sizeBytes = if (f.isFile) f.length() else 0L,
                    lastModified = f.lastModified(),
                )
            }
            if (listed != null) {
                return@withContext listed.sortedWith(
                    compareByDescending<RootFileInfo> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) },
                )
            }
        }

        val shizukuService = shizukuShellService
        if (shizukuService != null) {
            val escaped = escapeShellArg(path)
            val res = runCatching {
                shizukuService.execCommand("ls -1aF $escaped")
            }.getOrNull()
            if (res != null && res.size >= 2 && res[0] == "0") {
                val base = if (path == "/") "" else path.trimEnd('/')
                val entries = res[1]
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != "./" && it != "../" && it != "." && it != ".." }
                    .map { raw ->
                        val isDir = raw.endsWith("/")
                        val cleanName = raw.trimEnd('/', '*', '@', '|', '=')
                        RootFileInfo(
                            name = cleanName,
                            path = "$base/$cleanName",
                            isDirectory = isDir,
                            sizeBytes = 0L,
                            lastModified = 0L,
                        )
                    }
                    .sortedWith(
                        compareByDescending<RootFileInfo> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) },
                    )
                    .toList()
                return@withContext entries
            }
        }

        // Standard File fallback (readable paths like /sdcard, app files, /system)
        runCatching {
            val dir = File(path)
            dir.listFiles()?.map { f ->
                RootFileInfo(
                    name = f.name,
                    path = f.absolutePath,
                    isDirectory = f.isDirectory,
                    sizeBytes = if (f.isFile) f.length() else 0L,
                    lastModified = f.lastModified(),
                )
            }?.sortedWith(
                compareByDescending<RootFileInfo> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) },
            ) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Read a text file using Root (SuFile) or standard File fallback. Returns null on failure. */
    suspend fun readFile(path: String): String? = withContext(Dispatchers.IO) {
        val rootShell = activeRootShell?.takeIf { it.isRoot && it.isAlive }
            ?: Shell.getCachedShell()?.takeIf { it.isRoot && it.isAlive }
        if (rootShell != null) {
            return@withContext runCatching {
                val suFile = SuFile(path).apply { shell = rootShell }
                SuFileInputStream.open(suFile).bufferedReader().use { it.readText() }
            }.getOrNull()
        }
        val shizukuService = shizukuShellService
        if (shizukuService != null) {
            val res = runCatching { shizukuService.execCommand("cat ${escapeShellArg(path)}") }.getOrNull()
            if (res != null && res.size >= 2 && res[0] == "0") return@withContext res[1]
        }
        runCatching { File(path).readText() }.getOrNull()
    }

    /** Write [content] to a file using Root (SuFile) or standard File fallback. */
    suspend fun writeFile(path: String, content: String): Boolean = withContext(Dispatchers.IO) {
        val rootShell = activeRootShell?.takeIf { it.isRoot && it.isAlive }
            ?: Shell.getCachedShell()?.takeIf { it.isRoot && it.isAlive }
        if (rootShell != null) {
            return@withContext runCatching {
                val suFile = SuFile(path).apply { shell = rootShell }
                SuFileOutputStream.open(suFile).bufferedWriter().use { it.write(content) }
                true
            }.getOrDefault(false)
        }
        runCatching {
            File(path).writeText(content)
            true
        }.getOrDefault(false)
    }

    /** Delete a file or directory (recursively). */
    suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        execute("rm -rf ${escapeShellArg(path)}").success
    }

    /** Copy a file. */
    suspend fun copyFile(source: String, destination: String): Boolean = withContext(Dispatchers.IO) {
        execute("cp -r ${escapeShellArg(source)} ${escapeShellArg(destination)}").success
    }

    // --- Device tools -----------------------------------------------------------

    /** Remount /system read-write (requires uid 0 root). */
    suspend fun remountSystemRw(): CommandResult {
        if (!isRooted) return CommandResult.failure("Requires uid 0 root access", "mount -o remount,rw /system")
        return execute("mount -o remount,rw /system")
    }

    /** Remount /system read-only (requires uid 0 root). */
    suspend fun remountSystemRo(): CommandResult {
        if (!isRooted) return CommandResult.failure("Requires uid 0 root access", "mount -o remount,ro /system")
        return execute("mount -o remount,ro /system")
    }

    /** Set a system property (Root or Shizuku ADB). */
    suspend fun setSystemProp(key: String, value: String): CommandResult = execute("setprop $key $value")

    /** Clear package data (Root or Shizuku ADB). */
    suspend fun clearPackageData(packageName: String): CommandResult = execute("pm clear $packageName")

    /** Force-stop a package (Root or Shizuku ADB). */
    suspend fun forceStop(packageName: String): CommandResult = execute("am force-stop $packageName")

    /** Grant a runtime permission to a package (Root or Shizuku ADB). */
    suspend fun grantPermission(packageName: String, permission: String): CommandResult = execute("pm grant $packageName $permission")

    /** Revoke a runtime permission from a package (Root or Shizuku ADB). */
    suspend fun revokePermission(packageName: String, permission: String): CommandResult = execute("pm revoke $packageName $permission")

    /** Install an APK silently (Root or Shizuku ADB). */
    suspend fun installApk(apkPath: String): CommandResult = execute("pm install -r ${escapeShellArg(apkPath)}")

    /** Uninstall a package (Root or Shizuku ADB). */
    suspend fun uninstallPackage(packageName: String, keepData: Boolean = false): CommandResult {
        val flags = if (keepData) "-k" else ""
        return execute("pm uninstall $flags $packageName")
    }

    /** Reboot the device (requires uid 0 root). */
    suspend fun reboot(mode: RebootMode = RebootMode.Normal): CommandResult {
        val cmd = when (mode) {
            RebootMode.Normal -> "reboot"
            RebootMode.Recovery -> "reboot recovery"
            RebootMode.Bootloader -> "reboot bootloader"
            RebootMode.FastbootD -> "reboot fastbootd"
        }
        if (!isRooted) return CommandResult.failure("Requires uid 0 root access", cmd)
        return execute(cmd)
    }

    // --- History ----------------------------------------------------------------

    fun clearHistory() {
        synchronized(_history) {
            _history.clear()
            _historyFlow.value = emptyList()
        }
    }

    private fun addHistory(record: OperationRecord) {
        synchronized(_history) {
            if (_history.size >= 200) _history.removeFirst()
            _history.addLast(record)
            _historyFlow.value = _history.toList()
        }
    }

    // --- Internals --------------------------------------------------------------

    private fun recordAndReturn(command: String, success: Boolean, output: String): CommandResult {
        val record = OperationRecord(
            timestamp = System.currentTimeMillis(),
            command = command,
            success = success,
            output = output,
        )
        addHistory(record)
        return if (success) {
            CommandResult.success(output, command)
        } else {
            CommandResult.failure(output, command)
        }
    }

    private fun runLocalCommand(command: String): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
        val exitCode = process.waitFor()
        (exitCode == 0) to output.trimEnd()
    }.getOrElse { t ->
        false to (t.message ?: t.javaClass.simpleName)
    }

    private fun findSuBinaries(): List<String> {
        val pathDirs = System.getenv("PATH")
            ?.split(':')
            ?.filter { it.isNotBlank() }
            ?.map { "${it.trimEnd('/')}/su" }
            .orEmpty()
        return (candidateSuPaths + pathDirs)
            .distinct()
            .filter { path ->
                runCatching {
                    val file = File(path)
                    file.exists() && file.canExecute()
                }.getOrDefault(false)
            }
    }

    private fun isShizukuBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun isShizukuPermissionGranted(): Boolean = runCatching {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun bindShizukuService() {
        val context = appContext ?: return
        if (shizukuShellService != null) return
        runCatching {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, ParadoxShellService::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("paradox_shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            Shizuku.bindUserService(args, shizukuServiceConnection)
        }
    }

    private fun updateStateFromShizuku(connected: Boolean, remoteUid: Int?) {
        if (isRooted) {
            refreshDiagnosticsSnapshot(lastNote = "Root shell active (uid 0)")
            return
        }
        if (connected) {
            if (remoteUid == 0) {
                _rootState.value = RootState.Granted
                _privilegeMode.value = PrivilegeMode.Root
                refreshDiagnosticsSnapshot(activeUid = 0, lastNote = "Shizuku root service active (uid 0)")
            } else {
                _privilegeMode.value = PrivilegeMode.ShizukuAdb
                refreshDiagnosticsSnapshot(
                    activeUid = remoteUid ?: 2000,
                    lastNote = "Shizuku ADB service active (uid ${remoteUid ?: 2000})",
                )
            }
        }
    }

    private fun refreshDiagnosticsSnapshot(
        detectedSu: List<String> = _diagnostics.value.detectedSuPaths,
        activeUid: Int = _diagnostics.value.activeUid,
        shellStatus: Int = _diagnostics.value.shellStatus,
        lastNote: String = _diagnostics.value.lastNote,
    ) {
        _diagnostics.value = Diagnostics(
            detectedSuPaths = detectedSu,
            activeUid = activeUid,
            shellStatus = shellStatus,
            shizukuRunning = isShizukuBinderAlive(),
            shizukuPermissionGranted = isShizukuBinderAlive() && isShizukuPermissionGranted(),
            lastNote = lastNote,
        )
    }

    private fun escapeShellArg(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    // --- Models -----------------------------------------------------------------

    enum class RootState { Unknown, Granted, Denied }

    enum class PrivilegeMode { Checking, Root, ShizukuAdb, StandardShell }

    enum class RebootMode { Normal, Recovery, Bootloader, FastbootD }

    data class Diagnostics(
        val detectedSuPaths: List<String> = emptyList(),
        val activeUid: Int = Process.myUid(),
        val shellStatus: Int = Shell.UNKNOWN,
        val shizukuRunning: Boolean = false,
        val shizukuPermissionGranted: Boolean = false,
        val lastNote: String = "",
    )

    data class CommandResult(
        val success: Boolean,
        val output: String,
        val command: String,
    ) {
        companion object {
            fun success(output: String, command: String) = CommandResult(true, output, command)

            fun failure(output: String, command: String) = CommandResult(false, output, command)
        }
    }

    data class RootFileInfo(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModified: Long,
    ) {
        val formattedSize: String
            get() = when {
                sizeBytes < 1024 -> "${sizeBytes}B"
                sizeBytes < 1024 * 1024 -> "${sizeBytes / 1024}KB"
                else -> "${"%.1f".format(sizeBytes / (1024.0 * 1024.0))}MB"
            }

        val formattedDate: String
            get() = if (lastModified > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    .format(Date(lastModified))
            } else {
                ""
            }
    }

    data class OperationRecord(
        val timestamp: Long,
        val command: String,
        val success: Boolean,
        val output: String,
    ) {
        val formattedTime: String
            get() = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                .format(Date(timestamp))
    }
}
