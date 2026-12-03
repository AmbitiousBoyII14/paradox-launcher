/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

import android.view.Surface

data class GpuBridgeInfo(
    val gles3Ok: Boolean = false,
    val vendor: String = "",
    val renderer: String = "Software Fallback",
    val version: String = "",
    val fps: Int = 0,
    val gpuCmds: Long = 0,
)

object VmFramebufferBridge {
    const val INPUT_TOUCH_DOWN = 1
    const val INPUT_TOUCH_MOVE = 2
    const val INPUT_TOUCH_UP = 3
    const val INPUT_KEY_DOWN = 4
    const val INPUT_KEY_UP = 5
    const val INPUT_KEY_CHAR = 6

    @Volatile
    private var loaded: Boolean = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("paradox_fbbridge")
            loaded = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun initFramebuffer(shmPath: String, width: Int, height: Int): Boolean {
        if (!ensureLoaded()) return false
        return nativeInitFramebuffer(shmPath, width, height)
    }

    fun attachSurface(surface: Surface, shmPath: String, gpuSockPath: String): Long {
        if (!ensureLoaded()) return 0L
        return nativeAttachSurface(surface, shmPath, gpuSockPath)
    }

    fun detachSurface(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        nativeDetachSurface(handle)
    }

    fun sendInput(inputSockPath: String, type: Int, x: Int, y: Int, code: Int = 0): Boolean {
        if (!ensureLoaded()) return false
        return nativeSendInput(inputSockPath, type, x, y, code)
    }

    /** Send a single ASCII / control character (Backspace=8, Enter=10) to the active guest ART window. */
    fun sendChar(inputSockPath: String, ch: Int): Boolean {
        return sendInput(inputSockPath, INPUT_KEY_CHAR, 0, 0, ch)
    }

    /** Stream a string of characters (optionally followed by Enter) to the active guest ART window. */
    fun sendText(inputSockPath: String, text: String, pressEnter: Boolean = false): Boolean {
        if (!ensureLoaded()) return false
        var ok = true
        for (c in text) {
            val code = c.code
            if (code in 32..126) {
                ok = nativeSendInput(inputSockPath, INPUT_KEY_CHAR, 0, 0, code) && ok
            }
        }
        if (pressEnter) {
            ok = nativeSendInput(inputSockPath, INPUT_KEY_CHAR, 0, 0, 10) && ok
        }
        return ok
    }

    fun readTelemetry(shmPath: String): FbTelemetry {
        if (!ensureLoaded()) return FbTelemetry()
        val arr = nativeReadTelemetry(shmPath)
        if (arr.size < 4) return FbTelemetry()
        return FbTelemetry(
            frameSeq = arr[0],
            guestPid = arr[1],
            guestUid = arr[2],
            active = arr[3] != 0L,
            flags = arr[3],
        )
    }

    fun getPresenterInfo(handle: Long): GpuBridgeInfo {
        if (handle == 0L || !ensureLoaded()) return GpuBridgeInfo()
        val kv = VmProbeParser.parseKeyValues(nativeGetPresenterInfo(handle))
        return GpuBridgeInfo(
            gles3Ok = kv["gles_ok"] == "1",
            renderer = kv["renderer"].orEmpty().ifBlank { "Software" },
            version = kv["version"].orEmpty(),
            fps = kv["fps"]?.toIntOrNull() ?: 0,
            gpuCmds = kv["gpu_cmds"]?.toLongOrNull() ?: 0L,
        )
    }

    fun probeEglGles3(): GpuBridgeInfo {
        if (!ensureLoaded()) return GpuBridgeInfo(renderer = "JNI bridge unavailable")
        val kv = VmProbeParser.parseKeyValues(nativeProbeEglGles3())
        return GpuBridgeInfo(
            gles3Ok = kv["gles3_ok"] == "1",
            vendor = kv["vendor"].orEmpty(),
            renderer = kv["renderer"].orEmpty().ifBlank { kv["error"].orEmpty().ifBlank { "Unavailable" } },
            version = kv["version"].orEmpty(),
        )
    }

    private external fun nativeInitFramebuffer(shmPath: String, width: Int, height: Int): Boolean
    private external fun nativeAttachSurface(surface: Surface, shmPath: String, gpuSockPath: String): Long
    private external fun nativeDetachSurface(handle: Long)
    private external fun nativeSendInput(inputSockPath: String, type: Int, x: Int, y: Int, code: Int): Boolean
    private external fun nativeReadTelemetry(shmPath: String): LongArray
    private external fun nativeGetPresenterInfo(handle: Long): String
    private external fun nativeProbeEglGles3(): String
}
