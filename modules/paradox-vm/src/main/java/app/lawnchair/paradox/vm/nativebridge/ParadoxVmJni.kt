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

package app.lawnchair.paradox.vm.nativebridge

import android.view.Surface

/**
 * Safe JNI wrapper around libparadox_vm_jni.so.
 * Gracefully degrades if native libraries are unavailable so normal launcher operation never crashes.
 */
object ParadoxVmJni {
    val isLoaded: Boolean = runCatching {
        System.loadLibrary("paradox_vm_jni")
        true
    }.getOrDefault(false)

    fun engineVersion(): String = if (isLoaded) {
        runCatching { getNativeEngineVersion() }.getOrDefault("paradox-vm-native/error")
    } else {
        "paradox-vm-native/unloaded"
    }

    fun attachSurface(instanceId: String, fbPath: String, width: Int, height: Int, surface: Surface): Boolean {
        if (!isLoaded) return false
        return runCatching {
            attachFramebufferSurface(instanceId, fbPath, width, height, surface)
        }.getOrDefault(false)
    }

    fun detachSurface(instanceId: String) {
        if (!isLoaded) return
        runCatching { detachFramebufferSurface(instanceId) }
    }

    private external fun getNativeEngineVersion(): String

    private external fun attachFramebufferSurface(
        instanceId: String,
        fbPath: String,
        width: Int,
        height: Int,
        surface: Surface,
    ): Boolean

    private external fun detachFramebufferSurface(instanceId: String)
}
