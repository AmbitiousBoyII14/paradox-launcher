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

package app.lawnchair.paradox.vm.bridge

import app.lawnchair.paradox.vm.model.VmExecResult

/**
 * Controlled privilege interface injected by the host launcher (Paradox RootCore).
 * Keeps :modules:paradox-vm completely decoupled from Lawnchair internals while reusing
 * Paradox's verified libsu root shell, Shizuku privileged shell, and standard shell fallback.
 */
interface VmPrivilegeBridge {
    /** Human-readable active privilege tier (e.g., "Root (uid 0)", "Shizuku (uid 2000)", "Standard Shell"). */
    fun activePrivilegeLabel(): String

    /** True only when host root (uid 0) is genuinely active. */
    fun hasHostRoot(): Boolean

    /** True when Shizuku is running and granted. */
    fun hasShizuku(): Boolean

    /**
     * Executes a shell command using the highest available privilege tier (host root -> Shizuku -> local sh).
     * When [preferGlobalMountNamespace] is true and host root is available, runs inside the global mount namespace.
     */
    suspend fun executeHostCommand(
        command: String,
        preferGlobalMountNamespace: Boolean = true,
    ): VmExecResult
}
