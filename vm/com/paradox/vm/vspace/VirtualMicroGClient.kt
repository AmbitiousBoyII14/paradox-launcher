/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Binder IPC client running inside guest `:vp0..:vp3` processes that bridges guest calls to
 * VM-installed `microG Services` (`com.google.android.gms`) and `microG Companion`
 * (`com.android.vending`) running inside the dedicated `:vgms` process ([VirtualMicroGHostService]).
 *
 * Completely isolates every guest app from host phone Google Play Services & Play Store while
 * allowing Modern Ops (PairIP `ILicensingService`), Qwen Studio (Google Sign-In), Play Games,
 * GCM/FCM, and microG Companion to share one live VM microG session backed by [VirtualAccountManager].
 */
object VirtualMicroGClient {

    const val DESCRIPTOR = "com.paradox.vm.IVirtualMicroGBridge"

    const val TX_PING = IBinder.FIRST_CALL_TRANSACTION + 0
    const val TX_BIND_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TX_START_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 2
    const val TX_GET_PROVIDER = IBinder.FIRST_CALL_TRANSACTION + 3
    const val TX_SEND_BROADCAST = IBinder.FIRST_CALL_TRANSACTION + 4
    const val TX_GET_AUTH_TOKEN = IBinder.FIRST_CALL_TRANSACTION + 5
    const val TX_RESOLVE_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 6
    const val TX_GOOGLE_SIGN_IN = IBinder.FIRST_CALL_TRANSACTION + 7

    data class GoogleSignInIpcResult(
        val success: Boolean,
        val email: String,
        val idToken: String,
        val accessToken: String,
        val serverAuthCode: String,
        val googleUserId: String,
        val displayName: String,
        val givenName: String,
        val familyName: String,
        val photoUrl: String,
        val signInExtrasBytes: ByteArray?,
        val errorMessage: String,
    )

    const val PKG_GMS = "com.google.android.gms"
    const val PKG_GSF = "com.google.android.gsf"
    const val PKG_VENDING = "com.android.vending"

    private val remoteRef = AtomicReference<IBinder?>(null)
    private val connectLock = Any()
    @Volatile private var connectLatch: CountDownLatch? = null
    @Volatile private var connectStartedAtMs: Long = 0L
    @Volatile private var activeConnection: ServiceConnection? = null
    @Volatile private var activeVmId: String = ""
    @Volatile private var hasVmGms: Boolean = false
    @Volatile private var hasVmVending: Boolean = false

    private val worker = Executors.newCachedThreadPool { r ->
        Thread(r, "paradox-vgms-ipc").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Pure JVM-testable classifier: returns true when a service/broadcast Intent targets
     * microG Services (`com.google.android.gms`), GSF (`com.google.android.gsf`), or
     * microG Companion (`com.android.vending`).
     */
    /**
     * v2.2: Play Services' own "chimera" plumbing.
     *
     * Real GMS announces an `Application`-level switch with
     * `startService(Intent(act=com.google.android.gms.chimera.container.CHIMERA_LOG, pkg=com.google.android.gms))`.
     * That service is declared `android:exported="false"` in GMS's manifest, so when the VM hosts GMS
     * inside its OWN process the call reaches the real ActivityManager, which rejects it:
     *
     *   SecurityException: Not allowed to start service ... without permission
     *   not exported from uid 10162
     *
     * Because our Instrumentation wrapper rethrows that into
     * `Instrumentation.onException`, the exception kills the `:vgms` process, taking every hosted
     * Google service down with it — which is why Gmail's account setup stops answering after a few
     * seconds (2026-12-03 03:49:55 and 03:50:00, right after `SetupAddressesActivity` resumed).
     *
     * These calls are pure telemetry/logging inside GMS. There is nothing for the guest to lose if
     * they are swallowed, and everything to lose if they are not, so they are classified here and
     * answered locally.
     */
    /**
     * v2.14: is a token mint in flight? Used by the UI stall watchdog so a stalled guest can be
     * reported as "waiting on Google auth" instead of the generic "startup chain" line.
     */
    @Volatile internal var authBridgeInFlight: Boolean = false

    internal fun isAuthBridgeBusy(): Boolean = authBridgeInFlight

    internal fun isSelfOnlyGmsPlumbing(targetPkg: String?, action: String?): Boolean {
        val pkg = targetPkg.orEmpty()
        val act = action.orEmpty()
        val isGmsPkg = pkg == PKG_GMS || pkg == PKG_GSF || pkg == PKG_VENDING
        if (!isGmsPkg) return false
        return act.startsWith("com.google.android.gms.chimera.") ||
            act.startsWith("com.google.android.gms.common.container.") ||
            act == "com.google.android.gms.chimera.container.CHIMERA_LOG" ||
            act.contains("PhenotypeCommit") ||
            act.contains("LOCAL_LOG")
    }

    internal fun isMicroGTargetIntent(targetPkg: String?, action: String?): Boolean {
        val pkg = targetPkg.orEmpty()
        val act = action.orEmpty()
        if (pkg == PKG_GMS || pkg == PKG_GSF || pkg == PKG_VENDING) return true
        return act.startsWith("com.google.android.gms.") ||
            act.startsWith("com.google.android.c2dm.") ||
            act.startsWith("com.google.firebase.") ||
            act.startsWith("com.android.vending.") ||
            act.startsWith("org.microg.gms.")
    }

    /**
     * Pure JVM-testable classifier: returns true when a ContentProvider authority belongs to
     * microG Services, GSF, or microG Companion.
     */
    internal fun isMicroGAuthority(authority: String?): Boolean {
        val clean = authority?.substringAfter('@')?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean.startsWith("com.google.android.gms") ||
            clean.startsWith("com.google.android.gsf") ||
            clean.startsWith("com.android.vending") ||
            clean.startsWith("org.microg.gms")
    }

    /**
     * Pure JVM-testable target package resolver for an implicit microG/Play intent.
     */
    internal fun resolveTargetMicroGPackage(targetPkg: String?, action: String?): String {
        val pkg = targetPkg.orEmpty()
        if (pkg == PKG_VENDING) return PKG_VENDING
        if (pkg == PKG_GMS || pkg == PKG_GSF) return PKG_GMS
        val act = action.orEmpty()
        return if (act.startsWith("com.android.vending.")) PKG_VENDING else PKG_GMS
    }

    /**
     * Inspects `<vmRootfs>/data/app/` to discover whether microG Services and/or microG Companion
     * are installed in this VM, and wires [VirtualAccountManager.authTokenProvider] to `:vgms`.
     */
    fun initForGuestProcess(hostContext: Context, vmId: String, guestPkg: String) {
        val resolvedVmId = vmId.ifBlank { "default" }
        activeVmId = resolvedVmId
        val appDir = File(hostContext.filesDir, "vms/$resolvedVmId/rootfs/data/app")
        hasVmGms = File(appDir, "$PKG_GMS/base.apk").isFile
        hasVmVending = File(appDir, "$PKG_VENDING/base.apk").isFile

        if (!isAvailableForTarget(PKG_GMS) && !isAvailableForTarget(PKG_VENDING)) {
            return
        }

        VirtualSpaceDebugger.log(
            "VGMS_CLIENT",
            "VM microG bridge enabled for $guestPkg (vm=$resolvedVmId, gms=$hasVmGms, vending=$hasVmVending)",
            hostContext,
        )

        // Pre-warm :vgms asynchronously if this guest isn't microG Services itself
        if (guestPkg != PKG_GMS && guestPkg != PKG_VENDING) {
            worker.execute {
                ensureConnected(hostContext, timeoutMs = 4000L)
            }
        }

        // Delegate AccountManager.getAuthToken cache misses straight to :vgms microG AccountAuthenticator
        if (hasVmGms && guestPkg != PKG_GMS) {
            VirtualAccountManager.authTokenProvider = { account, authTokenType, options, callback ->
                worker.execute {
                    val result = requestAuthTokenSync(hostContext, resolvedVmId, guestPkg, account, authTokenType, options)
                    if (result != null) {
                        callback(result, 0, null)
                    } else {
                        callback(null, android.accounts.AccountManager.ERROR_CODE_CANCELED, "microG auth token unavailable")
                    }
                }
                true
            }
        }
    }

    fun isAvailableForTarget(targetPkg: String): Boolean = when (targetPkg) {
        PKG_VENDING -> hasVmVending
        PKG_GMS, PKG_GSF -> hasVmGms
        else -> hasVmGms || hasVmVending
    }

    fun canBridgeService(guestPkg: String, intent: Intent?): Boolean {
        if (intent == null) return false
        val rawPkg = intent.component?.packageName ?: intent.`package`
        if (!isMicroGTargetIntent(rawPkg, intent.action)) return false
        val targetPkg = resolveTargetMicroGPackage(rawPkg, intent.action)
        // If the guest IS that exact microG package, handle locally in-process instead of looping to :vgms
        if (guestPkg == targetPkg) return false
        return isAvailableForTarget(targetPkg)
    }

    fun canBridgeProvider(guestPkg: String, authority: String?): Boolean {
        if (!isMicroGAuthority(authority)) return false
        val clean = authority?.substringAfter('@')?.trim().orEmpty()
        val isVendingAuth = clean.startsWith("com.android.vending")
        if (guestPkg == PKG_GMS && !isVendingAuth) return false
        if (guestPkg == PKG_VENDING && isVendingAuth) return false
        return if (isVendingAuth) hasVmVending else hasVmGms
    }

    private fun resetConnection(appCtx: Context, expectedConn: ServiceConnection? = null) {
        val toUnbind: ServiceConnection?
        val oldLatch: CountDownLatch?
        synchronized(connectLock) {
            if (expectedConn != null && activeConnection != null && activeConnection !== expectedConn) {
                return
            }
            remoteRef.set(null)
            oldLatch = connectLatch
            connectLatch = null
            connectStartedAtMs = 0L
            toUnbind = activeConnection
            activeConnection = null
        }
        oldLatch?.countDown()
        if (toUnbind != null) {
            runCatching { appCtx.unbindService(toUnbind) }
        }
    }

    private fun ensureConnected(hostContext: Context, timeoutMs: Long = 5000L): IBinder? {
        remoteRef.get()?.takeIf { it.isBinderAlive }?.let { return it }
        val appCtx = hostContext.applicationContext
        val maxAttempts = if (timeoutMs >= 5000L) 2 else 1
        for (attempt in 1..maxAttempts) {
            remoteRef.get()?.takeIf { it.isBinderAlive }?.let { return it }
            val latch: CountDownLatch
            var createdConn: ServiceConnection? = null
            synchronized(connectLock) {
                remoteRef.get()?.takeIf { it.isBinderAlive }?.let { return it }
                val existingLatch = connectLatch
                val staleAttempt = existingLatch != null &&
                    connectStartedAtMs > 0L &&
                    (System.currentTimeMillis() - connectStartedAtMs) > 5000L
                if (staleAttempt) {
                    val staleConn = activeConnection
                    connectLatch = null
                    connectStartedAtMs = 0L
                    activeConnection = null
                    existingLatch?.countDown()
                    if (staleConn != null) runCatching { appCtx.unbindService(staleConn) }
                }
                val liveLatch = connectLatch
                if (liveLatch != null && liveLatch.count > 0) {
                    latch = liveLatch
                } else {
                    latch = CountDownLatch(1)
                    connectLatch = latch
                    connectStartedAtMs = System.currentTimeMillis()
                    val svcIntent = Intent(appCtx, VirtualMicroGHostService::class.java).apply {
                        putExtra(VirtualSpaceRuntime.EXTRA_VM_ID, activeVmId)
                    }
                    lateinit var conn: ServiceConnection
                    conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            remoteRef.set(service)
                            synchronized(connectLock) {
                                if (activeConnection === conn) {
                                    connectLatch = null
                                    connectStartedAtMs = 0L
                                }
                            }
                            latch.countDown()
                            VirtualSpaceDebugger.log("VGMS_CLIENT", "Connected to :vgms microG bridge host", appCtx)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            VirtualSpaceDebugger.warn("VGMS_CLIENT", "Disconnected from :vgms microG bridge host", appCtx)
                            resetConnection(appCtx, conn)
                        }

                        override fun onBindingDied(name: ComponentName?) {
                            VirtualSpaceDebugger.warn("VGMS_CLIENT", "Binding died to :vgms microG bridge host — resetting", appCtx)
                            resetConnection(appCtx, conn)
                        }

                        override fun onNullBinding(name: ComponentName?) {
                            VirtualSpaceDebugger.warn("VGMS_CLIENT", "Null binding from :vgms microG bridge host — resetting", appCtx)
                            resetConnection(appCtx, conn)
                        }
                    }
                    activeConnection = conn
                    createdConn = conn
                    val bound = runCatching {
                        appCtx.bindService(
                            svcIntent,
                            conn,
                            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                        )
                    }.onFailure { err ->
                        VirtualSpaceDebugger.warn("VGMS_CLIENT", "bindService(:vgms) failed: ${err.message}", appCtx)
                    }.getOrDefault(false)
                    if (!bound) {
                        connectLatch = null
                        connectStartedAtMs = 0L
                        activeConnection = null
                        latch.countDown()
                    }
                }
            }
            val perAttemptTimeout = if (maxAttempts > 1) (timeoutMs / maxAttempts).coerceAtLeast(3500L) else timeoutMs
            runCatching { latch.await(perAttemptTimeout, TimeUnit.MILLISECONDS) }
            remoteRef.get()?.takeIf { it.isBinderAlive }?.let { return it }
            // Timed out without connecting — clear stuck latch so subsequent callers / retry can rebind cleanly!
            resetConnection(appCtx, createdConn)
            if (attempt < maxAttempts) {
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "bindService(:vgms) attempt $attempt timed out — retrying fresh bind", appCtx)
            }
        }
        return remoteRef.get()?.takeIf { it.isBinderAlive }
    }

    /**
     * Asynchronously binds a service hosted in `:vgms` (`com.google.android.gms` or
     * `com.android.vending`) and invokes `serviceConn.connected(comp, remoteBinder, false)` on
     * the guest's main thread — identical to real Android `bindService()`.
     */
    fun bindRemoteServiceAsync(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        intent: Intent,
        serviceConn: Any?,
    ): Int {
        val rawPkg = intent.component?.packageName ?: intent.`package`
        val targetPkg = resolveTargetMicroGPackage(rawPkg, intent.action)
        val fallbackCls = intent.component?.className?.takeIf { it.isNotBlank() }
            ?: intent.action?.takeIf { it.isNotBlank() }
            ?: targetPkg
        val intentCopy = Intent(intent)
        worker.execute {
            val binder = ensureConnected(hostContext, timeoutMs = 6000L)
            if (binder == null) {
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "bindRemoteService failed: :vgms unreachable (pkg=$targetPkg act=${intentCopy.action})", hostContext)
                // Milestone 25: NEVER leave the guest connection hanging forever — deliver a
                // framework-shaped bind failure so GoogleApiManager / ad SDKs inside games
                // (Takashi, Modern Ops) fail fast instead of being stuck on loading!
                deliverServiceBindFailed(serviceConn, ComponentName(targetPkg, fallbackCls))
                return@execute
            }
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(guest.vmId.ifBlank { activeVmId })
                data.writeString(guest.packageName)
                data.writeString(guest.apkPath)
                data.writeString(targetPkg)
                intentCopy.writeToParcel(data, 0)
                if (binder.transact(TX_BIND_SERVICE, data, reply, 0)) {
                    reply.readException()
                    val ok = reply.readInt() == 1
                    val resolvedCls = reply.readString().orEmpty()
                    val remoteSvcBinder = if (ok) reply.readStrongBinder() else null
                    if (ok && remoteSvcBinder != null && serviceConn != null) {
                        val comp = ComponentName(targetPkg, resolvedCls.ifBlank { targetPkg })
                        // Milestone 22: Wrap remote IGmsServiceBroker binders so Linux Binder nested
                        // synchronous callback re-entrancy (transaction_stack) NEVER runs onPostInitComplete
                        // -> GoogleApiManager.onInstanceConnected on the guest's UI main thread.
                        val deliveredBinder = VirtualSpaceRuntime.wrapBinderIfGmsBroker(
                            hostContext,
                            remoteSvcBinder,
                            resolvedCls.ifBlank { targetPkg },
                        )
                        mainHandler.post {
                            deliverServiceConnected(hostContext, serviceConn, comp, deliveredBinder)
                        }
                        VirtualSpaceDebugger.log(
                            "VGMS_CLIENT",
                            "Bound :vgms service $targetPkg/$resolvedCls for ${guest.packageName} (act=${intentCopy.action})",
                            hostContext,
                        )
                    } else {
                        VirtualSpaceDebugger.warn(
                            "VGMS_CLIENT",
                            ":vgms bind returned null for $targetPkg (act=${intentCopy.action}, resolved=$resolvedCls)",
                            hostContext,
                        )
                        // Milestone 25: microG does not implement every GMS service (ads, games, cast...).
                        // Surface the failure to the guest instead of a silent eternal hang!
                        deliverServiceBindFailed(serviceConn, ComponentName(targetPkg, resolvedCls.ifBlank { fallbackCls }))
                    }
                } else {
                    // Milestone 25: :vgms did not answer TX_BIND_SERVICE — fail the connection explicitly.
                    deliverServiceBindFailed(serviceConn, ComponentName(targetPkg, fallbackCls))
                }
            } catch (t: Throwable) {
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_BIND_SERVICE error: ${t.javaClass.simpleName}: ${t.message}", hostContext)
                deliverServiceBindFailed(serviceConn, ComponentName(targetPkg, fallbackCls))
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        return 1
    }

    /**
     * Milestone 25: Delivers an explicit bind-failure signal to a guest ServiceConnection using
     * real Android framework semantics: `onNullBinding(ComponentName)` on API 28+ (bindService
     * returned true but the service produced no binder), with `onServiceDisconnected` fallback
     * on API 26-27. Posted on the guest's main thread, exactly like Android's LoadedApk
     * ServiceDispatcher, so GoogleApiManager / ad SDKs schedule reconnect-backoff or fail fast
     * instead of waiting forever when `:vgms` is unreachable or microG lacks the GMS service.
     */
    private fun deliverServiceBindFailed(serviceConn: Any?, comp: ComponentName) {
        if (serviceConn == null) return
        mainHandler.post {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val mNull = VirtualSpaceReflect.findMethod(serviceConn.javaClass, "onNullBinding", ComponentName::class.java)
                    if (mNull != null) {
                        VirtualSpaceReflect.invoke(serviceConn, mNull, comp)
                        return@post
                    }
                }
                val mDisc = VirtualSpaceReflect.findMethod(serviceConn.javaClass, "onServiceDisconnected", ComponentName::class.java)
                if (mDisc != null) VirtualSpaceReflect.invoke(serviceConn, mDisc, comp)
            }
        }
    }

    fun startRemoteServiceAsync(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        intent: Intent,
    ): ComponentName {
        val rawPkg = intent.component?.packageName ?: intent.`package`
        val targetPkg = resolveTargetMicroGPackage(rawPkg, intent.action)
        val fallbackComp = intent.component ?: ComponentName(targetPkg, intent.action ?: targetPkg)
        val intentCopy = Intent(intent)
        worker.execute {
            val binder = ensureConnected(hostContext, timeoutMs = 5000L) ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(guest.vmId.ifBlank { activeVmId })
                data.writeString(guest.packageName)
                data.writeString(guest.apkPath)
                data.writeString(targetPkg)
                intentCopy.writeToParcel(data, 0)
                if (binder.transact(TX_START_SERVICE, data, reply, 0)) {
                    reply.readException()
                    val ok = reply.readInt() == 1
                    val resolvedCls = reply.readString().orEmpty()
                    VirtualSpaceDebugger.log(
                        "VGMS_CLIENT",
                        "Started :vgms service $targetPkg/$resolvedCls (ok=$ok act=${intentCopy.action})",
                        hostContext,
                    )
                }
            } catch (t: Throwable) {
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_START_SERVICE error: ${t.message}", hostContext)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        return fallbackComp
    }

    fun sendRemoteBroadcastAsync(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        intent: Intent,
    ): Boolean {
        val rawPkg = intent.component?.packageName ?: intent.`package`
        val targetPkg = resolveTargetMicroGPackage(rawPkg, intent.action)
        val intentCopy = Intent(intent)
        worker.execute {
            val binder = ensureConnected(hostContext, timeoutMs = 4000L) ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(guest.vmId.ifBlank { activeVmId })
                data.writeString(guest.packageName)
                data.writeString(guest.apkPath)
                data.writeString(targetPkg)
                intentCopy.writeToParcel(data, 0)
                binder.transact(TX_SEND_BROADCAST, data, reply, 0)
                reply.readException()
            } catch (t: Throwable) {
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_SEND_BROADCAST error: ${t.message}", hostContext)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        return true
    }

    /**
     * Fetches a live `IContentProvider` binder from `:vgms` and wraps it into an Android
     * `ContentProviderHolder` so guest `ContentResolver` queries hit VM's microG providers directly.
     */
    @SuppressLint("PrivateApi")
    fun acquireRemoteProviderHolder(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        authority: String,
    ): Any? {
        val cleanAuth = authority.substringAfter('@').trim()
        // Never block the main UI thread waiting on initial :vgms bind for > 1.5s
        val isMain = Looper.myLooper() == Looper.getMainLooper()
        val binder = ensureConnected(hostContext, timeoutMs = if (isMain) 1500L else 5000L) ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(guest.vmId.ifBlank { activeVmId })
            data.writeString(guest.packageName)
            data.writeString(guest.apkPath)
            data.writeString(cleanAuth)
            if (!binder.transact(TX_GET_PROVIDER, data, reply, 0)) return null
            reply.readException()
            val ok = reply.readInt() == 1
            if (!ok) return null
            val provInfo = ProviderInfo.CREATOR.createFromParcel(reply)
            val provBinder = reply.readStrongBinder() ?: return null
            val cpNativeCls = Class.forName("android.content.ContentProviderNative")
            val asIface = VirtualSpaceReflect.findMethod(cpNativeCls, "asInterface", IBinder::class.java)
                ?: return null
            val iProvider = VirtualSpaceReflect.invoke(null, asIface, provBinder) ?: return null
            val holderCls = Class.forName("android.app.ContentProviderHolder")
            val ctor = holderCls.getDeclaredConstructor(ProviderInfo::class.java).apply { isAccessible = true }
            val holder = ctor.newInstance(provInfo)
            VirtualSpaceReflect.setField(holder, "provider", iProvider)
            VirtualSpaceReflect.setField(holder, "noReleaseNeeded", true)
            VirtualSpaceDebugger.log(
                "VGMS_CLIENT",
                "Bridged :vgms ContentProvider $cleanAuth -> ${provInfo.name} for ${guest.packageName}",
                hostContext,
            )
            holder
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_GET_PROVIDER($cleanAuth) error: ${t.message}", hostContext)
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun resolveRemoteServiceInfo(
        hostContext: Context,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        intent: Intent,
    ): ServiceInfo? {
        val rawPkg = intent.component?.packageName ?: intent.`package`
        val targetPkg = resolveTargetMicroGPackage(rawPkg, intent.action)
        val binder = (remoteRef.get()?.takeIf { it.isBinderAlive }
            ?: if (Looper.myLooper() != Looper.getMainLooper()) ensureConnected(hostContext, 2000L) else null)
            ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(guest.vmId.ifBlank { activeVmId })
            data.writeString(targetPkg)
            intent.writeToParcel(data, 0)
            if (!binder.transact(TX_RESOLVE_SERVICE, data, reply, 0)) return null
            reply.readException()
            val ok = reply.readInt() == 1
            if (!ok) null else ServiceInfo.CREATOR.createFromParcel(reply)
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun requestAuthTokenSync(
        hostContext: Context,
        vmId: String,
        callerPkg: String,
        account: Account,
        authTokenType: String,
        options: Bundle?,
    ): Bundle? {
        val binder = ensureConnected(hostContext, timeoutMs = 6000L) ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(vmId)
            data.writeString(callerPkg)
            account.writeToParcel(data, 0)
            data.writeString(authTokenType)
            data.writeBundle(options ?: Bundle())
            if (!binder.transact(TX_GET_AUTH_TOKEN, data, reply, 0)) return null
            reply.readException()
            val ok = reply.readInt() == 1
            if (!ok) null else reply.readBundle(VirtualMicroGClient::class.java.classLoader)
        } catch (t: Throwable) {
            VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_GET_AUTH_TOKEN($authTokenType) error: ${t.message}", hostContext)
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * Milestone 17: Synchronously performs real Google Sign-In via `:vgms` microG Services
     * (`org.microg.gms.auth.AuthManager`), minting authentic OAuth2 access tokens, Google JWT ID
     * tokens, Server Auth Codes, and `GoogleSignIn` `Intent` extras for both legacy
     * `SignInHubActivity` (Qwen Studio) and Android 14-16 `CredentialManager` (DeepSeek).
     */
    fun performGoogleSignInSync(
        hostContext: Context,
        vmId: String,
        callerPkg: String,
        callerApk: String,
        account: Account,
        serverClientId: String = "",
        scopesCsv: String = "openid email profile",
        requestIdToken: Boolean = true,
        requestServerAuthCode: Boolean = false,
        forceRefreshToken: Boolean = false,
        nonce: String = "",
        configParcelBytes: ByteArray? = null,
    ): GoogleSignInIpcResult {
        val resolvedVmId = vmId.ifBlank { activeVmId.ifBlank { "default" } }
        activeVmId = resolvedVmId
        var lastError = "Could not connect to VM microG (:vgms) host"
        for (attempt in 1..2) {
            val binder = ensureConnected(hostContext, timeoutMs = 8000L)
            if (binder == null) {
                lastError = "Could not connect to VM microG (:vgms) host"
                if (attempt == 1) continue
                break
            }
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(resolvedVmId)
                data.writeString(callerPkg)
                data.writeString(callerApk)
                account.writeToParcel(data, 0)
                data.writeString(serverClientId)
                data.writeString(scopesCsv)
                data.writeInt(if (requestIdToken) 1 else 0)
                data.writeInt(if (requestServerAuthCode) 1 else 0)
                data.writeInt(if (forceRefreshToken) 1 else 0)
                data.writeString(nonce)
                data.writeByteArray(configParcelBytes)
                if (!binder.transact(TX_GOOGLE_SIGN_IN, data, reply, 0)) {
                    lastError = "Binder transact TX_GOOGLE_SIGN_IN failed"
                    resetConnection(hostContext.applicationContext)
                    if (attempt == 1) continue
                    break
                }
                reply.readException()
                val ok = reply.readInt() == 1
                val email = reply.readString().orEmpty()
                val idToken = reply.readString().orEmpty()
                val accessToken = reply.readString().orEmpty()
                val serverAuthCode = reply.readString().orEmpty()
                val googleUserId = reply.readString().orEmpty()
                val displayName = reply.readString().orEmpty()
                val givenName = reply.readString().orEmpty()
                val familyName = reply.readString().orEmpty()
                val photoUrl = reply.readString().orEmpty()
                val extrasBytes = reply.createByteArray()
                val errMsg = reply.readString().orEmpty()
                return GoogleSignInIpcResult(
                    success = ok,
                    email = email.ifBlank { account.name },
                    idToken = idToken,
                    accessToken = accessToken,
                    serverAuthCode = serverAuthCode,
                    googleUserId = googleUserId,
                    displayName = displayName,
                    givenName = givenName,
                    familyName = familyName,
                    photoUrl = photoUrl,
                    signInExtrasBytes = extrasBytes,
                    errorMessage = errMsg,
                )
            } catch (t: Throwable) {
                val root = VirtualSpaceDebugger.rootCause(t)
                lastError = "${root.javaClass.simpleName}: ${root.message}"
                VirtualSpaceDebugger.warn("VGMS_CLIENT", "TX_GOOGLE_SIGN_IN($callerPkg, attempt=$attempt) error: $lastError", hostContext)
                if (root is android.os.DeadObjectException || !binder.isBinderAlive) {
                    resetConnection(hostContext.applicationContext)
                    if (attempt == 1) continue
                }
                break
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        return GoogleSignInIpcResult(
            success = false, email = account.name, idToken = "", accessToken = "",
            serverAuthCode = "", googleUserId = "", displayName = "", givenName = "",
            familyName = "", photoUrl = "", signInExtrasBytes = null,
            errorMessage = lastError,
        )
    }

    fun performGoogleSignInAsync(
        hostContext: Context,
        vmId: String,
        callerPkg: String,
        callerApk: String,
        account: Account,
        serverClientId: String = "",
        scopesCsv: String = "openid email profile",
        requestIdToken: Boolean = true,
        requestServerAuthCode: Boolean = false,
        forceRefreshToken: Boolean = false,
        nonce: String = "",
        configParcelBytes: ByteArray? = null,
        callback: (GoogleSignInIpcResult) -> Unit,
    ) {
        worker.execute {
            val res = performGoogleSignInSync(
                hostContext = hostContext,
                vmId = vmId,
                callerPkg = callerPkg,
                callerApk = callerApk,
                account = account,
                serverClientId = serverClientId,
                scopesCsv = scopesCsv,
                requestIdToken = requestIdToken,
                requestServerAuthCode = requestServerAuthCode,
                forceRefreshToken = forceRefreshToken,
                nonce = nonce,
                configParcelBytes = configParcelBytes,
            )
            callback(res)
        }
    }

    private fun deliverServiceConnected(
        hostContext: Context?,
        serviceConn: Any,
        comp: ComponentName,
        binder: IBinder,
    ) {
        // m38: delivery failures are SURFACED now (root cause + raw IServiceConnection fallback);
        // the old bare runCatching swallowed them and the games connect stalled forever.
        VirtualSpaceRuntime.GuestBindDelivery.deliver(hostContext, "VGMS_CLIENT", serviceConn, comp, binder)
    }
}
