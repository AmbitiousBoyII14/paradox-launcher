/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Lightweight bound priority-elevation service living inside each isolated `:vp0..:vp3` process.
 *
 * Bound by [VirtualSpaceLauncher] with `BIND_AUTO_CREATE | BIND_IMPORTANT | BIND_ABOVE_CLIENT`
 * so Android / Vivo LMK preserves the active guest `:vpX` process's foreground/visible priority
 * during trampoline handoffs, orientation changes, and heavy native game startup — without needing
 * Android 14-16 foreground-service notification permissions.
 */
abstract class BaseVirtualSlotKeepAliveService : Service() {
    private val localBinder = Binder()

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onUnbind(intent: Intent?): Boolean = false
}

class VirtualSlotKeepAliveServiceP0 : BaseVirtualSlotKeepAliveService()
class VirtualSlotKeepAliveServiceP1 : BaseVirtualSlotKeepAliveService()
class VirtualSlotKeepAliveServiceP2 : BaseVirtualSlotKeepAliveService()
class VirtualSlotKeepAliveServiceP3 : BaseVirtualSlotKeepAliveService()
