package com.paradox.vm.vspace

import android.util.Log
import java.io.File

/**
 * JNI bridge for `libparadox_io.so` — Paradox VM's pure ELF GOT/PLT Native I/O Path Virtualizer.
 *
 * When active inside a guest `:vpX` process:
 * - Guest apps see authentic `/storage/emulated/0` (and `/sdcard`) paths across Android APIs
 *   (`Environment.getExternalStorageDirectory()`, `StorageVolume.mPath`, `EXTERNAL_STORAGE`)
 *   AND across `File.getCanonicalPath()` / `realpath()` / `getcwd()`.
 * - Every native & Java POSIX filesystem operation inside `libopenjdk.so`, `libjavacore.so`,
 *   `libandroid_runtime.so`, `libsqlite.so`, and loaded guest `.so` libraries transparently
 *   redirects `/storage/emulated/0`, `/sdcard`, `/mnt/sdcard`, `/storage/self/primary`,
 *   `/data/media/0`, and removable `/storage/XXXX-XXXX` into `<vmRootfs>/sdcard` with 100%
 *   VM isolation.
 * - Automatically bypassed for anti-cheat/PairIP games (`hideRootSu == true`) so memory-integrity
 *   checks remain completely untouched.
 */
object ParadoxNativeIo {

    private const val TAG = "ParadoxNativeIo"

    @Volatile
    private var libraryLoaded: Boolean = false

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var activeSdcardPath: String = ""
        private set

    @Volatile
    var hookedSlotsCount: Int = 0
        private set

    /**
     * Installs ELF GOT/PLT I/O path virtualization for [vmSdcardPath] in the current guest process.
     * Safe to invoke from JVM unit tests (returns `false` cleanly if native library is unavailable).
     */
    @Synchronized
    fun install(vmSdcardPath: String): Boolean {
        if (vmSdcardPath.isBlank() || !vmSdcardPath.startsWith("/")) return false
        val normalized = vmSdcardPath.trimEnd('/')
        if (active && activeSdcardPath == normalized) {
            refresh()
            return true
        }
        return runCatching {
            File(normalized).mkdirs()
            if (!libraryLoaded) {
                System.loadLibrary("paradox_io")
                libraryLoaded = true
            }
            val hooked = nativeInstall(normalized)
            if (hooked > 0) {
                activeSdcardPath = normalized
                hookedSlotsCount = hooked
                active = true
                runCatching {
                    Log.i(TAG, "Active: /storage/emulated/0 -> $normalized (hooked=$hooked GOT/PLT slots)")
                }
                true
            } else {
                runCatching {
                    Log.w(TAG, "libparadox_io installed but hooked 0 slots; keeping direct sdcard fallback")
                }
                active = false
                false
            }
        }.onFailure { err ->
            runCatching {
                Log.w(TAG, "Native I/O virtualizer unavailable (${err.javaClass.simpleName}: ${err.message}); using direct sdcard fallback")
            }
            active = false
        }.getOrDefault(false)
    }

    /**
     * Scans any newly loaded guest `.so` libraries (O(1) skip for already-hooked libraries)
     * and patches their GOT/PLT I/O slots.
     */
    fun refresh(): Int {
        if (!active || !libraryLoaded) return 0
        return runCatching {
            val delta = nativeRefresh()
            if (delta > 0) {
                hookedSlotsCount += delta
                runCatching {
                    Log.i(TAG, "Refreshed native I/O hooks (+$delta slots, total=$hookedSlotsCount)")
                }
            }
            delta
        }.getOrDefault(0)
    }

    @JvmStatic
    private external fun nativeInstall(vmSdcardPath: String): Int

    @JvmStatic
    private external fun nativeRefresh(): Int
}
