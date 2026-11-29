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

package app.lawnchair.paradox.vm.engine

import app.lawnchair.paradox.vm.model.VmInstance
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class VmInstanceStore(private val storeFile: File) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private val _instances = MutableStateFlow(loadFromDisk())
    val instances: StateFlow<List<VmInstance>> = _instances.asStateFlow()

    @Synchronized
    fun upsert(instance: VmInstance) {
        val current = _instances.value.toMutableList()
        val idx = current.indexOfFirst { it.id == instance.id }
        if (idx >= 0) {
            current[idx] = instance
        } else {
            current.add(0, instance)
        }
        _instances.value = current
        persist(current)
    }

    @Synchronized
    fun delete(instanceId: String) {
        val updated = _instances.value.filterNot { it.id == instanceId }
        _instances.value = updated
        persist(updated)
    }

    fun getById(instanceId: String): VmInstance? = _instances.value.firstOrNull { it.id == instanceId }

    private fun loadFromDisk(): List<VmInstance> {
        if (!storeFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<VmInstance>>(storeFile.readText())
        }.getOrDefault(emptyList())
    }

    private fun persist(list: List<VmInstance>) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(json.encodeToString(list))
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(json.encodeToString(list))
                tmp.delete()
            }
        }
    }
}
