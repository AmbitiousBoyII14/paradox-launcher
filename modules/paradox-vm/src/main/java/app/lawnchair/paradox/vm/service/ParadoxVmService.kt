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

package app.lawnchair.paradox.vm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import app.lawnchair.paradox.vm.ParadoxVmModule
import app.lawnchair.paradox.vm.nativebridge.ParadoxVmJni
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Controlled Foreground Service & Binder IPC boundary for the Paradox VM module.
 * Only runs while one or more Android guest containers are booting or active.
 */
class ParadoxVmService : Service() {
    private val json = Json { ignoreUnknownKeys = true }

    private val binder = object : IParadoxVmService.Stub() {
        override fun getEngineVersion(): String = ParadoxVmJni.engineVersion()

        override fun probeHostCapabilitiesJson(): String {
            val engine = ParadoxVmModule.engineOrNull() ?: return "{}"
            val caps = runBlocking { engine.probeHostCapabilities() }
            return json.encodeToString(caps)
        }

        override fun listInstancesJson(): String {
            val engine = ParadoxVmModule.engineOrNull() ?: return "[]"
            return json.encodeToString(engine.instances.value)
        }

        override fun startInstance(instanceId: String): Boolean {
            val engine = ParadoxVmModule.engineOrNull() ?: return false
            return runBlocking { engine.startInstance(instanceId).isSuccess }
        }

        override fun stopInstance(instanceId: String, forceKill: Boolean): Boolean {
            val engine = ParadoxVmModule.engineOrNull() ?: return false
            return runBlocking { engine.stopInstance(instanceId, forceKill).isSuccess }
        }

        override fun resetInstance(instanceId: String): Boolean {
            val engine = ParadoxVmModule.engineOrNull() ?: return false
            return runBlocking { engine.resetInstance(instanceId).isSuccess }
        }

        override fun execInGuest(instanceId: String, command: String): String {
            val engine = ParadoxVmModule.engineOrNull() ?: return "Paradox VM module not initialized"
            val res = runBlocking { engine.execInGuest(instanceId, command) }
            return res.combinedOutput
        }

        override fun installApkInGuest(instanceId: String, hostApkPath: String): Boolean {
            val engine = ParadoxVmModule.engineOrNull() ?: return false
            return runBlocking { engine.installApkFromHostPath(instanceId, hostApkPath).isSuccess }
        }

        override fun getInstanceDiagnostics(instanceId: String): String {
            val engine = ParadoxVmModule.engineOrNull() ?: return "Paradox VM module not initialized"
            return runBlocking { engine.getDiagnostics(instanceId) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildNotification())
                START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Paradox Virtual Machines",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Keeps active Android guest containers running"
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): Notification {
        val count = ParadoxVmModule.engineOrNull()?.runtimeStates?.value?.values
            ?.count { it.status == app.lawnchair.paradox.vm.model.VmStatus.RUNNING || it.status == app.lawnchair.paradox.vm.model.VmStatus.BOOTING }
            ?: 0
        val text = when (count) {
            0 -> "Paradox VM runtime active"
            1 -> "1 Android guest container running"
            else -> "$count Android guest containers running"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Paradox VM")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        const val ACTION_START = "app.lawnchair.paradox.vm.ACTION_START"
        const val ACTION_STOP = "app.lawnchair.paradox.vm.ACTION_STOP"
        private const val CHANNEL_ID = "paradox_vm_runtime"
        private const val NOTIFICATION_ID = 4401
    }
}
