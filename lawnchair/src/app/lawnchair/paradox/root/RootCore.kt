package app.lawnchair.paradox.root

import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.topjohnwu.superuser.io.SuFileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Paradox Launcher — RootCore
 *
 * Provides optional root integration via libsu.
 * All root features are gated behind [isRooted]; the launcher
 * operates normally when root is unavailable.
 */
object RootCore {

    // --- State ------------------------------------------------------------------

    private val _rootState = MutableStateFlow<RootState>(RootState.Unknown)
    val rootState: StateFlow<RootState> = _rootState

    val isRooted: Boolean
        get() = _rootState.value == RootState.Granted

    // Operation history ring buffer (max 200 entries)
    private val _history = ArrayDeque<OperationRecord>(200)
    val history: List<OperationRecord>
        get() = synchronized(_history) { _history.toList() }

    // --- Initialisation ---------------------------------------------------------

    /**
     * Call once at launcher startup (non-blocking; runs on [Dispatchers.IO]).
     * Safe to call even when root is not available.
     */
    suspend fun initialise() = withContext(Dispatchers.IO) {
        // Default builder can only be set once before the main shell is created.
        runCatching {
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_REDIRECT_STDERR)
                    .setTimeout(10),
            )
        }
        val available = Shell.rootAccess()
        _rootState.value = if (available) RootState.Granted else RootState.Denied
    }

    // --- Command execution -------------------------------------------------------

    /**
     * Execute a root shell command.
     * Returns [CommandResult] regardless of root availability.
     */
    suspend fun execute(command: String): CommandResult = withContext(Dispatchers.IO) {
        if (!isRooted) {
            return@withContext CommandResult.failure("Root not available", command)
        }
        val result = Shell.cmd(command).exec()
        val output = result.out.joinToString("\n")
        val record = OperationRecord(
            timestamp = System.currentTimeMillis(),
            command = command,
            success = result.isSuccess,
            output = output,
        )
        addHistory(record)
        if (result.isSuccess) {
            CommandResult.success(output, command)
        } else {
            CommandResult.failure(output, command)
        }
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

    /** List files in [path] with root access. */
    suspend fun listFiles(path: String): List<RootFileInfo> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext emptyList()
        val dir = SuFile(path)
        dir.listFiles()?.map { f ->
            RootFileInfo(
                name = f.name,
                path = f.absolutePath,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L,
                lastModified = f.lastModified(),
            )
        } ?: emptyList()
    }

    /** Read a text file as root. Returns null on failure. */
    suspend fun readFile(path: String): String? = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext null
        runCatching {
            SuFileInputStream.open(SuFile(path)).bufferedReader().use { it.readText() }
        }.getOrNull()
    }

    /** Write [content] to a file as root. Returns true on success. */
    suspend fun writeFile(path: String, content: String): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext false
        runCatching {
            SuFileOutputStream.open(SuFile(path)).bufferedWriter().use { it.write(content) }
            true
        }.getOrDefault(false)
    }

    /** Delete a file or directory (recursively) as root. */
    suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext false
        execute("rm -rf \"$path\"").success
    }

    /** Copy a file as root. */
    suspend fun copyFile(source: String, destination: String): Boolean = withContext(Dispatchers.IO) {
        execute("cp -r \"$source\" \"$destination\"").success
    }

    // --- Device tools -----------------------------------------------------------

    /** Remount /system read-write (requires root). */
    suspend fun remountSystemRw(): CommandResult = execute("mount -o remount,rw /system")

    /** Remount /system read-only. */
    suspend fun remountSystemRo(): CommandResult = execute("mount -o remount,ro /system")

    /** Set a system property. */
    suspend fun setSystemProp(key: String, value: String): CommandResult = execute("setprop $key $value")

    /** Clear package data. */
    suspend fun clearPackageData(packageName: String): CommandResult = execute("pm clear $packageName")

    /** Force-stop a package. */
    suspend fun forceStop(packageName: String): CommandResult = execute("am force-stop $packageName")

    /** Grant a runtime permission to a package. */
    suspend fun grantPermission(packageName: String, permission: String): CommandResult = execute("pm grant $packageName $permission")

    /** Revoke a runtime permission from a package. */
    suspend fun revokePermission(packageName: String, permission: String): CommandResult = execute("pm revoke $packageName $permission")

    /** Install an APK as root (silent install). */
    suspend fun installApk(apkPath: String): CommandResult = execute("pm install -r \"$apkPath\"")

    /** Uninstall a package (including system apps). */
    suspend fun uninstallPackage(packageName: String, keepData: Boolean = false): CommandResult {
        val flags = if (keepData) "-k" else ""
        return execute("pm uninstall $flags $packageName")
    }

    /** Reboot the device. */
    suspend fun reboot(mode: RebootMode = RebootMode.Normal): CommandResult = execute(
        when (mode) {
            RebootMode.Normal -> "reboot"
            RebootMode.Recovery -> "reboot recovery"
            RebootMode.Bootloader -> "reboot bootloader"
            RebootMode.FastbootD -> "reboot fastbootd"
        },
    )

    // --- History ----------------------------------------------------------------

    fun clearHistory() = synchronized(_history) { _history.clear() }

    private fun addHistory(record: OperationRecord) {
        synchronized(_history) {
            if (_history.size >= 200) _history.removeFirst()
            _history.addLast(record)
        }
    }

    // --- Models -----------------------------------------------------------------

    enum class RootState { Unknown, Granted, Denied }

    enum class RebootMode { Normal, Recovery, Bootloader, FastbootD }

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
            get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(lastModified))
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
