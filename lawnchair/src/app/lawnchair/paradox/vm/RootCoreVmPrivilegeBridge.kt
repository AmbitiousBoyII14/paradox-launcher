package app.lawnchair.paradox.vm

import app.lawnchair.paradox.root.RootCore
import app.lawnchair.paradox.vm.bridge.VmPrivilegeBridge
import app.lawnchair.paradox.vm.model.VmExecResult

/**
 * Controlled adapter connecting :modules:paradox-vm to Paradox Launcher's RootCore
 * (libsu uid 0 -> Shizuku uid 2000/0 -> standard shell fallback).
 */
object RootCoreVmPrivilegeBridge : VmPrivilegeBridge {

    override fun activePrivilegeLabel(): String = when (RootCore.privilegeMode.value) {
        RootCore.PrivilegeMode.Root -> "Root (uid 0)"
        RootCore.PrivilegeMode.ShizukuAdb -> "Shizuku ADB (uid 2000)"
        RootCore.PrivilegeMode.Checking -> "Checking…"
        RootCore.PrivilegeMode.StandardShell -> "Standard Shell"
    }

    override fun hasHostRoot(): Boolean = RootCore.isRooted

    override fun hasShizuku(): Boolean = RootCore.isShizukuActive

    override suspend fun executeHostCommand(
        command: String,
        preferGlobalMountNamespace: Boolean,
    ): VmExecResult {
        val result = RootCore.execute(command)
        return if (result.success) {
            VmExecResult(exitCode = 0, stdout = result.output, stderr = "")
        } else {
            VmExecResult(exitCode = 1, stdout = "", stderr = result.output)
        }
    }
}
