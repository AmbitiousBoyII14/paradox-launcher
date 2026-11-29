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

package app.lawnchair.paradox.vm

import android.content.Context
import app.lawnchair.paradox.vm.bridge.VmPrivilegeBridge
import app.lawnchair.paradox.vm.engine.ParadoxVmEngine

/**
 * Lazy entry point for the modular :modules:paradox-vm engine.
 * Calling [register] stores only the application context and bridge reference —
 * zero threads, services, or native libraries are allocated until a user opens the VM manager.
 */
object ParadoxVmModule {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var bridge: VmPrivilegeBridge? = null

    @Volatile
    private var engineInstance: ParadoxVmEngine? = null

    fun register(context: Context, privilegeBridge: VmPrivilegeBridge) {
        appContext = context.applicationContext
        bridge = privilegeBridge
    }

    fun engine(): ParadoxVmEngine {
        engineInstance?.let { return it }
        synchronized(this) {
            engineInstance?.let { return it }
            val ctx = requireNotNull(appContext) { "ParadoxVmModule.register() must be called first" }
            val br = requireNotNull(bridge) { "ParadoxVmModule privilegeBridge not registered" }
            return ParadoxVmEngine(ctx, br).also { engineInstance = it }
        }
    }

    fun engineOrNull(): ParadoxVmEngine? = engineInstance ?: run {
        if (appContext != null && bridge != null) engine() else null
    }
}
