/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.paradox.vm.MainActivity
import app.lawnchair.R

class ParadoxVmService : Service() {

    companion object {
        private const val CHANNEL_ID = "paradox_vm_runtime"
        private const val NOTIF_ID = 1042
        private const val EXTRA_VM_NAME = "vm_name"
        private const val EXTRA_VM_ID = "vm_id"
        private const val ACTION_STOP = "com.paradox.vm.ACTION_STOP_VM"

        fun start(context: Context, vmId: String, vmName: String) {
            val intent = Intent(context, ParadoxVmService::class.java).apply {
                putExtra(EXTRA_VM_ID, vmId)
                putExtra(EXTRA_VM_NAME, vmName)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ParadoxVmService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val vmId = intent.getStringExtra(EXTRA_VM_ID)
            if (!vmId.isNullOrBlank()) {
                val engine = ParadoxVmEngine(applicationContext)
                Thread {
                    runCatching {
                        ProcessBuilder(engine.vmdBin.absolutePath, "stop", "--dir", engine.instanceDir(vmId).absolutePath)
                            .start()
                            .waitFor()
                    }
                }.start()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val vmId = intent?.getStringExtra(EXTRA_VM_ID).orEmpty()
        val vmName = intent?.getStringExtra(EXTRA_VM_NAME).orEmpty().ifBlank { "Paradox VM" }
        ensureChannel()
        val notification = buildNotification(vmId, vmName)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }
        return START_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Paradox VM Runtime",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps the rootless container hypervisor and vbinder broker active"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(vmId: String, vmName: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ParadoxVmService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_VM_ID, vmId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("$vmName running")
            .setContentText("Rootless ptrace hypervisor • vbinder • fb0 compositor active")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop VM", stopIntent)
            .build()
    }
}
