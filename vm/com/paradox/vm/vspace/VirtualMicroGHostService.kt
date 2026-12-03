/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated background `:vgms` host process that runs VM-installed `microG Services`
 * (`com.google.android.gms`) and `microG Companion` (`com.android.vending`) together in one
 * isolated VM process.
 *
 * Benefits:
 *  1. `microG Companion` (`com.android.vending.licensing.LicensingService`) can query
 *     `microG Services`'s `com.google.android.gms.microg.profile`, `microg.settings`, and
 *     `com.google.android.gsf.gservices` providers directly in-process with ZERO permission denials.
 *  2. Guest apps in `:vp0..:vp3` (Modern Ops, Qwen Studio, Play Games, etc.) bind live microG
 *     Services and Play Licensing (`ILicensingService`) directly across kernel Binder IPC — never
 *     touching host phone Google Play Services or leaking host phone Gmail accounts.
 *  3. Shares the VM's isolated [VirtualAccountManager] (`virtual_accounts.json`) and mints real
 *     Google OAuth2 / `androidmarket` tokens via microG's `AccountAuthenticatorService`.
 */
class VirtualMicroGHostService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val authWorker = Executors.newCachedThreadPool { r ->
        Thread(r, "vgms-auth-worker").apply { isDaemon = true }
    }
    private val ipcWorker = Executors.newCachedThreadPool { r ->
        Thread(r, "vgms-ipc-worker").apply { isDaemon = true }
    }
    private val initLock = Any()
    private val startIdSeq = AtomicInteger(1)

    /** m34: guest packages with a freshly minted Play Games token (GamesConnect stub armed). */
    private val gamesConnectPrimedPkgs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * m39: packages for which m36 proactive priming has already failed at least once
     * (accessTokenLen=0, idTokenLen=0). When set, GamesConnectStubBinder will deliver
     * onSignIn(SUCCESS) directly on the next signIn call rather than forwarding to microG
     * and entering the SIGN_IN_REQUIRED → ConsentSignInActivity instant-OK → infinite loop.
     */
    private val gamesConnectPrimingFailed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile private var loadedVmId: String = ""
    private val actionIndices = ConcurrentHashMap<String, ApkIntentFilterParser.ComponentActionIndex>()
    private val hostedServices = ConcurrentHashMap<String, HostedServiceEntry>()

    private data class HostedServiceEntry(
        val pkg: String,
        val className: String,
        val token: Binder,
        val service: Service,
    )

    private val bridgeBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(VirtualMicroGClient.DESCRIPTOR)
                return true
            }
            return when (code) {
                VirtualMicroGClient.TX_PING -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    ensureVmMicroGLoaded(vmId)
                    reply?.writeNoException()
                    reply?.writeInt(if (VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_GMS)) 1 else 0)
                    reply?.writeInt(if (VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_VENDING)) 1 else 0)
                    reply?.writeInt(VirtualAccountManager.listStoredAccounts().size)
                    true
                }
                VirtualMicroGClient.TX_BIND_SERVICE -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val callerApk = data.readString().orEmpty()
                    val targetPkg = data.readString().orEmpty()
                    val intent = Intent.CREATOR.createFromParcel(data)
                    handleBindService(vmId, callerPkg, callerApk, targetPkg, intent, reply)
                    true
                }
                VirtualMicroGClient.TX_START_SERVICE -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val callerApk = data.readString().orEmpty()
                    val targetPkg = data.readString().orEmpty()
                    val intent = Intent.CREATOR.createFromParcel(data)
                    handleStartService(vmId, callerPkg, callerApk, targetPkg, intent, reply)
                    true
                }
                VirtualMicroGClient.TX_GET_PROVIDER -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val callerApk = data.readString().orEmpty()
                    val authority = data.readString().orEmpty()
                    handleGetProvider(vmId, callerPkg, callerApk, authority, reply)
                    true
                }
                VirtualMicroGClient.TX_SEND_BROADCAST -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val callerApk = data.readString().orEmpty()
                    val targetPkg = data.readString().orEmpty()
                    val intent = Intent.CREATOR.createFromParcel(data)
                    handleSendBroadcast(vmId, callerPkg, callerApk, targetPkg, intent, reply)
                    true
                }
                VirtualMicroGClient.TX_GET_AUTH_TOKEN -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val account = Account.CREATOR.createFromParcel(data)
                    val authTokenType = data.readString().orEmpty()
                    val options = data.readBundle(VirtualMicroGHostService::class.java.classLoader)
                    handleGetAuthToken(vmId, callerPkg, account, authTokenType, options, reply)
                    true
                }
                VirtualMicroGClient.TX_RESOLVE_SERVICE -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val targetPkg = data.readString().orEmpty()
                    val intent = Intent.CREATOR.createFromParcel(data)
                    handleResolveService(vmId, targetPkg, intent, reply)
                    true
                }
                VirtualMicroGClient.TX_GOOGLE_SIGN_IN -> {
                    data.enforceInterface(VirtualMicroGClient.DESCRIPTOR)
                    val vmId = data.readString().orEmpty()
                    val callerPkg = data.readString().orEmpty()
                    val callerApk = data.readString().orEmpty()
                    val account = Account.CREATOR.createFromParcel(data)
                    val serverClientId = data.readString().orEmpty()
                    val scopesCsv = data.readString().orEmpty()
                    val requestIdToken = data.readInt() == 1
                    val requestServerAuthCode = data.readInt() == 1
                    val forceRefreshToken = data.readInt() == 1
                    val nonce = data.readString().orEmpty()
                    val configBytes = data.createByteArray()
                    handleGoogleSignIn(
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
                        configBytes = configBytes,
                        reply = reply,
                    )
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        val vmId = intent?.getStringExtra(VirtualSpaceRuntime.EXTRA_VM_ID).orEmpty()
        if (vmId.isNotBlank()) {
            authWorker.execute { runCatching { ensureVmMicroGLoaded(vmId) } }
        }
        return bridgeBinder
    }

    private fun ensureVmMicroGLoaded(rawVmId: String) {
        val vmId = rawVmId.ifBlank { "default" }
        if (loadedVmId == vmId && VirtualSpaceRuntime.companionPackages.isNotEmpty()) return

        synchronized(initLock) {
            if (loadedVmId == vmId && VirtualSpaceRuntime.companionPackages.isNotEmpty()) return
            val appCtx = applicationContext
            VirtualSpaceRuntime.unlockHiddenApis()
            VirtualAccountManager.initForVm(appCtx, vmId)
            VirtualSpaceHooks.installAllHooks(appCtx)
            VirtualSpaceHooks.installMainLooperGmsShield(appCtx)

            val vmRootfs = File(appCtx.filesDir, "vms/$vmId/rootfs")
            val pkgsToLoad = listOf(VirtualMicroGClient.PKG_GMS, VirtualMicroGClient.PKG_VENDING)
            for (pkg in pkgsToLoad) {
                val pkgDir = File(vmRootfs, "data/app/$pkg")
                val baseApk = File(pkgDir, "base.apk")
                if (!baseApk.isFile) continue
                runCatching {
                    val idx = ApkIntentFilterParser.readOrBuildIndex(pkgDir, baseApk)
                    actionIndices[pkg] = idx
                    val loaded = runOnMainBlocking(timeoutMs = 15_000L) {
                        VirtualSpaceRuntime.loadCompanionGuestPackage(
                            hostContext = appCtx,
                            vmId = vmId,
                            guestPkg = pkg,
                            pkgDir = pkgDir,
                            baseApk = baseApk,
                            dataDir = File(vmRootfs, "data/data/$pkg"),
                            actionIndex = idx,
                        )
                    }
                    if (loaded != null) {
                        VirtualSpaceRuntime.companionPackages[pkg] = loaded
                        VirtualSpaceDebugger.log(
                            "VGMS_HOST",
                            "Loaded $pkg in :vgms (services=${loaded.services.size}, actions=${idx.serviceActions.size}, providers=${loaded.providers.size})",
                            appCtx,
                        )
                    }
                }.onFailure { err ->
                    VirtualSpaceDebugger.warn("VGMS_HOST", "Failed loading $pkg in :vgms: ${err.javaClass.simpleName}: ${err.message}", appCtx)
                }
            }

            // Ensure activeGuest is set so AMS/PM/Account hooks stay active inside :vgms
            if (VirtualSpaceRuntime.activeGuest == null) {
                VirtualSpaceRuntime.activeGuest = VirtualSpaceRuntime.companionPackages[VirtualMicroGClient.PKG_GMS]
                    ?: VirtualSpaceRuntime.companionPackages[VirtualMicroGClient.PKG_VENDING]
            }

            // Wire in-process AccountManager.getAuthToken() -> microG AuthManager / AccountAuthenticator
            if (VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_GMS)) {
                VirtualAccountManager.authTokenProvider = { account, authTokenType, options, callback ->
                    authWorker.execute {
                        val b = fetchAuthTokenFromMicroG(account, authTokenType, options, callerPkgHint = "")
                        if (b != null) {
                            callback(b, 0, null)
                        } else {
                            callback(null, AccountManager.ERROR_CODE_CANCELED, "microG authenticator returned no token")
                        }
                    }
                    true
                }
            }

            // Wire companion service lookup so microG Companion inside :vgms can bind/start microG Services in-process
            VirtualSpaceRuntime.companionServiceResolver = { intent ->
                resolveHostedService(intent?.component?.packageName ?: intent?.`package`.orEmpty(), intent)
            }
            VirtualSpaceRuntime.companionServiceStarter = { intent, svcInfo ->
                val target = resolveHostedService(svcInfo.packageName, intent)
                if (target != null) {
                    val (guest, resolvedSi) = target
                    val comp = ComponentName(guest.packageName, resolvedSi.name)
                    val startId = startIdSeq.getAndIncrement()
                    val intentCopy = Intent(intent).apply {
                        component = comp
                        setExtrasClassLoader(guest.classLoader)
                    }
                    mainHandler.post {
                        runCatching {
                            getOrCreateHostedServiceOnMain(guest, resolvedSi.name)?.service?.onStartCommand(intentCopy, 0, startId)
                        }
                    }
                    comp
                } else {
                    ComponentName(svcInfo.packageName, svcInfo.name)
                }
            }
            VirtualSpaceRuntime.companionServiceBinder = { intent, svcInfo, svcConn ->
                val target = resolveHostedService(svcInfo.packageName, intent)
                if (target != null) {
                    val (guest, resolvedSi) = target
                    mainHandler.post {
                        runCatching {
                            val entry = getOrCreateHostedServiceOnMain(guest, resolvedSi.name)
                            val rawBinder = entry?.service?.onBind(Intent(intent).apply {
                                component = ComponentName(guest.packageName, resolvedSi.name)
                                setExtrasClassLoader(guest.classLoader)
                            })
                            if (rawBinder != null && svcConn != null) {
                                // Milestone 18: Wrap companion in-process IBinder in OffMainBinderWrapper
                                // and deliver connected() on ipcWorker (NEVER synchronously on mainHandler!)
                                // so SafetyNet/Integrity binding DroidGuardService cannot deadlock :vgms!
                                // m47: carry the service's own descriptor through the wrapper so
                                // getInterfaceDescriptor() is never null for the guest.
                                val wrapped = OffMainBinderWrapper(
                                    rawBinder,
                                    resolvedSi.name,
                                    fallbackDescriptor = descriptorOf(rawBinder, ""),
                                )
                                val comp = ComponentName(guest.packageName, resolvedSi.name)
                                VirtualSpaceDebugger.log(
                                    "VGMS_HOST",
                                    "Companion onBind OK: ${guest.packageName}/${resolvedSi.name}",
                                    applicationContext,
                                )
                                ipcWorker.execute {
                                    deliverLocalServiceConnected(svcConn, comp, wrapped)
                                }
                            }
                        }.onFailure { err ->
                            VirtualSpaceDebugger.warn(
                                "VGMS_HOST",
                                "Companion onBind(${resolvedSi.name}) failed: ${err.javaClass.simpleName}: ${err.message}",
                                applicationContext,
                            )
                        }
                    }
                    1
                } else {
                    0
                }
            }

            loadedVmId = vmId
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                ":vgms READY for vm=$vmId (packages=${VirtualSpaceRuntime.companionPackages.keys.joinToString(",")}, providers=${VirtualSpaceRuntime.localProviders.size}, accounts=${VirtualAccountManager.listStoredAccounts().size})",
                appCtx,
            )
        }
    }

    private fun registerCaller(vmId: String, callerPkg: String, callerApkPath: String) {
        if (callerPkg.isBlank()) return
        VirtualSpaceRuntime.lastBridgeCallerPkg = callerPkg
        val callingPid = Binder.getCallingPid()
        if (callingPid > 0 && callingPid != Process.myPid()) {
            VirtualSpaceRuntime.bridgeCallerPidToPkg[callingPid] = callerPkg
        }
        VirtualSpaceRuntime.registerCallerPackageInfo(applicationContext, vmId, callerPkg, callerApkPath)
    }

    private fun resolveHostedService(preferredPkg: String, intent: Intent?): Pair<VirtualSpaceRuntime.LoadedGuestApp, ServiceInfo>? {
        if (intent == null) return null
        val comp = intent.component
        val action = intent.action.orEmpty()

        val orderedPkgs = LinkedHashSet<String>()
        if (comp?.packageName?.isNotBlank() == true) orderedPkgs += comp.packageName
        if (preferredPkg.isNotBlank()) orderedPkgs += preferredPkg
        orderedPkgs += VirtualMicroGClient.PKG_GMS
        orderedPkgs += VirtualMicroGClient.PKG_VENDING

        for (pkg in orderedPkgs) {
            val guest = VirtualSpaceRuntime.companionPackages[pkg] ?: continue
            // 1. Explicit ComponentName match
            if (comp != null && comp.className.isNotBlank()) {
                val norm = normalizeClass(pkg, comp.className)
                if (norm in guest.services) {
                    return guest to guest.services.getValue(norm)
                }
                if (comp.packageName == pkg) {
                    return guest to ServiceInfo().apply {
                        packageName = pkg
                        name = norm
                        applicationInfo = guest.applicationInfo
                        processName = guest.applicationInfo.processName
                        exported = true
                        enabled = true
                    }
                }
            }
            // 2. Exact AndroidManifest.xml <intent-filter><action> match via ApkIntentFilterParser
            val idx = actionIndices[pkg]
            val mappedCls = idx?.resolveServiceClass(action)
            if (!mappedCls.isNullOrBlank()) {
                val si = guest.services[mappedCls] ?: ServiceInfo().apply {
                    packageName = pkg
                    name = mappedCls
                    applicationInfo = guest.applicationInfo
                    processName = guest.applicationInfo.processName
                    exported = true
                    enabled = true
                }
                return guest to si
            }
            // 3. Well-known fallback aliases for microG Services & microG Companion
            val wellKnown = wellKnownMicroGService(pkg, action)
            if (wellKnown != null && wellKnown in guest.services) {
                return guest to guest.services.getValue(wellKnown)
            }
        }
        return null
    }

    private fun wellKnownMicroGService(pkg: String, action: String): String? = when {
        pkg == VirtualMicroGClient.PKG_VENDING && (
            action == "com.android.vending.licensing.ILicensingService" ||
                action == "com.android.vending.licensing.IBackgroundLicensingService"
            ) -> "com.android.vending.licensing.LicensingService"
        pkg == VirtualMicroGClient.PKG_VENDING && action == "com.android.vending.billing.InAppBillingService.BIND" ->
            "com.android.vending.billing.InAppBillingService"
        pkg == VirtualMicroGClient.PKG_GMS && action == "android.accounts.AccountAuthenticator" ->
            "org.microg.gms.auth.AccountAuthenticatorService"
        pkg == VirtualMicroGClient.PKG_GMS && action == "com.google.android.gms.auth.GetToken" ->
            "org.microg.gms.auth.GetToken"
        pkg == VirtualMicroGClient.PKG_GMS && action.contains("checkin", ignoreCase = true) ->
            "org.microg.gms.checkin.CheckinService"
        pkg == VirtualMicroGClient.PKG_GMS && (action.contains("c2dm", ignoreCase = true) || action.contains("gcm", ignoreCase = true)) ->
            "org.microg.gms.gcm.PushRegisterService"
        else -> null
    }

    private fun handleBindService(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        targetPkg: String,
        intent: Intent,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        registerCaller(vmId, callerPkg, callerApk)
        val stubKind = VgmsServiceStubPolicy.classify(intent.action)

        // Non-licensing, non-games-connect stubs (AppShortcuts, DekuBroker) — serve immediately
        if (stubKind != VgmsServiceStubPolicy.StubKind.NONE &&
            stubKind != VgmsServiceStubPolicy.StubKind.GAMES_CONNECT &&
            stubKind != VgmsServiceStubPolicy.StubKind.LICENSING
        ) {
            val stub = when (stubKind) {
                VgmsServiceStubPolicy.StubKind.APPSHORTCUTS -> AppShortcutsStubBinder()
                VgmsServiceStubPolicy.StubKind.DEKU_BROKER -> DekuBrokerStubBinder(callerPkg)
                else -> null
            }
            if (stub == null) {
                reply?.writeNoException()
                reply?.writeInt(0)
                reply?.writeString("")
                return
            }
            reply?.writeNoException()
            reply?.writeInt(1)
            reply?.writeString("")
            reply?.writeStrongBinder(BinderGuard.guard(stub, "stub:${stubKind.name.lowercase()}"))
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m35: served ${stubKind.name.lowercase()} stub binder for $callerPkg act=${intent.action}",
                applicationContext,
            )
            return
        }

        // Licensing: try to resolve the real microG Companion service first
        if (stubKind == VgmsServiceStubPolicy.StubKind.LICENSING) {
            val resolved = resolveHostedService(targetPkg, intent)
            if (resolved != null) {
                val (guest, svcInfo) = resolved
                val intentCopy = Intent(intent).apply {
                    component = ComponentName(guest.packageName, svcInfo.name)
                    setExtrasClassLoader(guest.classLoader)
                }
                val binder = runOnMainBlocking(timeoutMs = 10_000L) {
                    val entry = getOrCreateHostedServiceOnMain(guest, svcInfo.name) ?: return@runOnMainBlocking null
                    startMicroGServiceLifecycle(entry.service)
                    runCatching { entry.service.onBind(intentCopy) }
                        .onFailure { err ->
                            VirtualSpaceDebugger.warn("VGMS_HOST", "onBind(${svcInfo.name}) threw: ${err.javaClass.simpleName}: ${err.message}", applicationContext)
                        }
                        .getOrNull()
                }
                if (binder != null) {
                    reply?.writeNoException()
                    reply?.writeInt(1)
                    reply?.writeString(svcInfo.name)
                    reply?.writeStrongBinder(BinderGuard.guard(binder, "licensing:${svcInfo.name}"))
                    VirtualSpaceDebugger.log(
                        "VGMS_HOST",
                        "Served real LicensingService onBind for caller=$callerPkg",
                        applicationContext,
                    )
                    return
                }
            }
            // Fallback: microG Companion not available or onBind failed — use responsive fallback
            // that returns RETRY instead of hanging indefinitely.
            val fallbackBinder = LicensingFallbackBinder(callerPkg)
            reply?.writeNoException()
            reply?.writeInt(1)
            reply?.writeString("com.android.vending.licensing.LicensingService")
            reply?.writeStrongBinder(BinderGuard.guard(fallbackBinder, "licensing-fallback"))
            VirtualSpaceDebugger.warn(
                "VGMS_HOST",
                "LicensingFallbackBinder served for $callerPkg (real microG Companion unavailable) — returning RETRY to prevent hang",
                applicationContext,
            )
            return
        }

        // GamesConnect and other services: resolve via hosted service path
        val resolved = resolveHostedService(targetPkg, intent)
        if (resolved == null) {
            VirtualSpaceDebugger.warn(
                "VGMS_HOST",
                "Unresolved service bind from $callerPkg: pkg=$targetPkg comp=${intent.component} " +
                    "act=${intent.action} — " +
                    VgmsServiceStubPolicy.describeNullBind(targetPkg, intent.action),
                applicationContext,
            )
            reply?.writeNoException()
            reply?.writeInt(0)
            reply?.writeString("")
            return
        }
        val (guest, svcInfo) = resolved
        val intentCopy = Intent(intent).apply {
            component = ComponentName(guest.packageName, svcInfo.name)
            setExtrasClassLoader(guest.classLoader)
        }
        val binder = runOnMainBlocking(timeoutMs = 10_000L) {
            val entry = getOrCreateHostedServiceOnMain(guest, svcInfo.name) ?: return@runOnMainBlocking null
            // m34: microG's GamesConnectService.sign-in runs in lifecycleScope.launchWhenStarted —
            // the hosted lifecycle never reached STARTED, so its callback NEVER fired. Start it!
            // m39: also advance lifecycle on CACHED entries (second bind, SDK retry) — previously
            // only new entries got lifecycle-advanced; a cached entry whose microG service was not
            // yet in STARTED would return a null-descriptor binder → ART assert SIGABRT in
            // writeInterfaceToken (observed: Zombie Catchers crash on GoogleApiHandle thread).
            startMicroGServiceLifecycle(entry.service)
            runCatching {
                entry.service.onBind(intentCopy)
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("VGMS_HOST", "onBind(${svcInfo.name}) threw: ${err.javaClass.simpleName}: ${err.message}", applicationContext)
            }.getOrNull()
        }
        // m34: wrap GamesConnectService — after a successful token mint for this caller the stub
        // answers signIn DIRECTLY with onSignIn(Status.SUCCESS, GamesSignInResponse(gameRunToken)).
        val servedBinder = if (stubKind == VgmsServiceStubPolicy.StubKind.GAMES_CONNECT && binder != null) {
            GamesConnectStubBinder(
                callerPkg = callerPkg,
                microGClassLoader = guest.classLoader,
                microGBinder = binder,
                isPrimed = {
                    val recordedAt = gamesConnectPrimedPkgs[callerPkg] ?: 0L
                    VgmsServiceStubPolicy.isPrimedFresh(recordedAt, System.currentTimeMillis())
                },
                // m44: lambda reads primingFailed at call time (not at bind time).
                // The first signIn usually arrives before m36's worker finishes, so a
                // lambda captured only when the set already contains the package never runs.
                onSignInUnprimed = onSignInUnprimedFor(callerPkg, guest),
            )
        } else {
            binder
        }
        if (stubKind == VgmsServiceStubPolicy.StubKind.GAMES_CONNECT && binder != null) {
            // m35: flush any pending captured callback for an already-primed caller
            // (covers SDK retries that rebind instead of reusing the old binder).
            drainPendingGamesConnectCallback(callerPkg)
            // m36: proactively prime Games auth when GamesConnect binds for an unprimed caller.
            // Covers subsequent launches where ConsentSignInActivity never shows — the game
            // would otherwise bind GamesConnect unprimed, capture its callback, and hang forever.
            val primed = gamesConnectPrimedPkgs[callerPkg] ?: 0L
            if (!VgmsServiceStubPolicy.isPrimedFresh(primed, System.currentTimeMillis())) {
                ipcWorker.execute {
                    runCatching {
                        val account = VirtualAccountManager.getAccounts("com.google").firstOrNull()
                            ?: VirtualAccountManager.getAccounts(null).firstOrNull()
                        if (account != null) {
                            val res = VirtualMicroGClient.performGoogleSignInSync(
                                hostContext = applicationContext,
                                vmId = vmId,
                                callerPkg = callerPkg,
                                callerApk = callerApk,
                                account = account,
                                serverClientId = "",
                                scopesCsv = "https://www.googleapis.com/auth/games https://www.googleapis.com/auth/games_lite openid email profile",
                                requestIdToken = true,
                                requestServerAuthCode = false,
                                forceRefreshToken = false,
                            )
                            if (!res.idToken.isNullOrBlank() || !res.accessToken.isNullOrBlank()) {
                                gamesConnectPrimedPkgs[callerPkg] = System.currentTimeMillis()
                                VirtualSpaceDebugger.log(
                                    "VGMS_HOST",
                                    "m36: proactively primed Games auth for $callerPkg idTokenLen=${res.idToken.length} accessTokenLen=${res.accessToken.length}",
                                    applicationContext,
                                )
                                drainPendingGamesConnectCallback(callerPkg)
                            } else {
                                // Mint returned empty. Mark primed so the next signIn takes the
                                // direct onSignIn(SUCCESS) path, and drain any callback already held.
                                // Do not forward that signIn to microG (m44).
                                gamesConnectPrimingFailed.add(callerPkg)
                                gamesConnectPrimedPkgs[callerPkg] = System.currentTimeMillis()
                                // m45: this is the decisive line for "stuck on loading": microG
                                // has no usable token for the caller, so the guest is handed a
                                // SYNTHETIC sign-in and Play Games-dependent startup silently
                                // degrades. Name the upstream error instead of only the lengths.
                                VirtualSpaceDebugger.warn(
                                    "VGMS_HOST",
                                    "m44: Games auth priming empty for $callerPkg " +
                                        "(idTokenLen=${res.idToken.length} accessTokenLen=${res.accessToken.length}) — " +
                                        "synthetic onSignIn, microG loop skipped. Upstream: " +
                                        (res.errorMessage.ifBlank { "microG returned no token and no error detail " +
                                            "(sign in to a Google account in this VM with an access token mintable for games/games_lite)" }),
                                    applicationContext,
                                )
                                drainPendingGamesConnectCallback(callerPkg)
                            }
                        } else {
                            gamesConnectPrimingFailed.add(callerPkg)
                            gamesConnectPrimedPkgs[callerPkg] = System.currentTimeMillis()
                            VirtualSpaceDebugger.warn(
                                "VGMS_HOST",
                                "m44: no VM Google account to prime Games auth for $callerPkg — synthetic onSignIn",
                                applicationContext,
                            )
                            drainPendingGamesConnectCallback(callerPkg)
                        }
                    }.onFailure { err ->
                        val root = VirtualSpaceDebugger.rootCause(err)
                        gamesConnectPrimingFailed.add(callerPkg)
                        gamesConnectPrimedPkgs[callerPkg] = System.currentTimeMillis()
                        VirtualSpaceDebugger.warn(
                            "VGMS_HOST",
                            "m44: Games auth priming threw for $callerPkg: ${root.javaClass.simpleName}: ${root.message} — synthetic onSignIn",
                            applicationContext,
                        )
                        drainPendingGamesConnectCallback(callerPkg)
                    }
                }
            }
        }
        reply?.writeNoException()
        if (servedBinder != null) {
            reply?.writeInt(1)
            reply?.writeString(svcInfo.name)
            reply?.writeStrongBinder(BinderGuard.guard(servedBinder, "hosted:${svcInfo.name}"))
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "Served onBind(${guest.packageName}/${svcInfo.name}) for caller=$callerPkg act=${intent.action}",
                applicationContext,
            )
        } else {
            reply?.writeInt(0)
            reply?.writeString(svcInfo.name)
        }
    }

    private fun handleStartService(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        targetPkg: String,
        intent: Intent,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        registerCaller(vmId, callerPkg, callerApk)
        val resolved = resolveHostedService(targetPkg, intent)
        if (resolved == null) {
            reply?.writeNoException()
            reply?.writeInt(0)
            reply?.writeString("")
            return
        }
        val (guest, svcInfo) = resolved
        val intentCopy = Intent(intent).apply {
            component = ComponentName(guest.packageName, svcInfo.name)
            setExtrasClassLoader(guest.classLoader)
        }
        val startId = startIdSeq.getAndIncrement()
        mainHandler.post {
            runCatching {
                val entry = getOrCreateHostedServiceOnMain(guest, svcInfo.name) ?: return@post
                entry.service.onStartCommand(intentCopy, 0, startId)
                VirtualSpaceDebugger.log("VGMS_HOST", "Served onStartCommand(${svcInfo.name}, startId=$startId) for $callerPkg", applicationContext)
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("VGMS_HOST", "onStartCommand(${svcInfo.name}) error: ${err.message}", applicationContext)
            }
        }
        reply?.writeNoException()
        reply?.writeInt(1)
        reply?.writeString(svcInfo.name)
    }

    private fun handleGetProvider(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        authority: String,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        registerCaller(vmId, callerPkg, callerApk)
        val clean = authority.substringAfter('@').trim()
        val entry = VirtualSpaceRuntime.localProviders[clean]
            ?: runOnMainBlocking(timeoutMs = 5000L) { VirtualSpaceRuntime.findLocalProvider(clean) }
        val iBinder = (entry?.iProvider as? IInterface)?.asBinder()
        reply?.writeNoException()
        if (entry != null && iBinder != null && reply != null) {
            reply.writeInt(1)
            entry.info.writeToParcel(reply, 0)
            reply.writeStrongBinder(BinderGuard.guard(iBinder, "provider:${entry.info.authority}"))
            VirtualSpaceDebugger.log("VGMS_HOST", "Served ContentProvider $clean -> ${entry.info.name} for $callerPkg", applicationContext)
        } else {
            reply?.writeInt(0)
        }
    }

    private fun handleSendBroadcast(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        targetPkg: String,
        intent: Intent,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        registerCaller(vmId, callerPkg, callerApk)
        val act = intent.action.orEmpty()
        val guest = VirtualSpaceRuntime.companionPackages[targetPkg]
            ?: VirtualSpaceRuntime.companionPackages[VirtualMicroGClient.PKG_GMS]
        if (guest != null) {
            val targets = LinkedHashSet<String>()
            intent.component?.className?.takeIf { it.isNotBlank() }?.let { targets += normalizeClass(guest.packageName, it) }
            actionIndices[guest.packageName]?.resolveReceiverClasses(act)?.let { targets.addAll(it) }
            if (targets.isNotEmpty()) {
                val intentCopy = Intent(intent).apply { setExtrasClassLoader(guest.classLoader) }
                val appCtx: Context = guest.application ?: applicationContext
                mainHandler.post {
                    for (clsName in targets) {
                        runCatching {
                            val cls = guest.classLoader.loadClass(clsName)
                            val recv = cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as? BroadcastReceiver
                                ?: return@runCatching
                            recv.onReceive(appCtx, intentCopy)
                            VirtualSpaceDebugger.log("VGMS_HOST", "Broadcast $act -> $clsName for $callerPkg", applicationContext)
                        }
                    }
                }
            }
        }
        reply?.writeNoException()
    }

    private fun handleResolveService(
        vmId: String,
        targetPkg: String,
        intent: Intent,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        val resolved = resolveHostedService(targetPkg, intent)
        reply?.writeNoException()
        if (resolved != null && reply != null) {
            reply.writeInt(1)
            resolved.second.writeToParcel(reply, 0)
        } else {
            reply?.writeInt(0)
        }
    }

    private fun handleGetAuthToken(
        vmId: String,
        callerPkg: String,
        account: Account,
        authTokenType: String,
        options: Bundle?,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        if (callerPkg.isNotBlank()) {
            VirtualSpaceRuntime.lastBridgeCallerPkg = callerPkg
            val callingPid = Binder.getCallingPid()
            if (callingPid > 0 && callingPid != Process.myPid()) {
                VirtualSpaceRuntime.bridgeCallerPidToPkg[callingPid] = callerPkg
            }
        }
        val result = fetchAuthTokenFromMicroG(account, authTokenType, options, callerPkgHint = callerPkg)
        reply?.writeNoException()
        if (result != null) {
            reply?.writeInt(1)
            reply?.writeBundle(result)
        } else {
            reply?.writeInt(0)
        }
    }

    /**
     * Milestone 17: Mints a real Google OAuth2 / `androidmarket` / `googleplay` token directly
     * through VM `microG Services`'s `org.microg.gms.auth.AuthManager` (bypassing
     * `AbstractAccountAuthenticator.Transport.checkBinderPermission()` SecurityException and
     * injecting authentic `androidPackageName` for `com.android.vending` Play Licensing!).
     */
    @SuppressLint("PrivateApi")
    private fun fetchAuthTokenFromMicroG(
        account: Account,
        authTokenType: String,
        options: Bundle?,
        callerPkgHint: String = "",
    ): Bundle? {
        // Fast path: check in-memory cache first
        val cached = VirtualAccountManager.peekAuthToken(account.name, account.type, authTokenType)
        if (!cached.isNullOrBlank()) {
            return Bundle().apply {
                putString(AccountManager.KEY_ACCOUNT_NAME, account.name)
                putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                putString(AccountManager.KEY_AUTHTOKEN, cached)
            }
        }

        val effectivePkg = resolveAuthCallerPackage(authTokenType, options, callerPkgHint)
        val gmsGuest = VirtualSpaceRuntime.companionPackages[VirtualMicroGClient.PKG_GMS]

        // v2.14: with a device-GMS back-end there is no org.microg.gms.auth.AuthManager to drive, so
        // every request fell through to a reflective authenticator call and came back empty:
        //   AuthManager(com.android.vending, oauth2:.../googleplay) returned no token
        //   fetchAuthTokenFromMicroG(...) failed: RemoteException: Service without Chimera impl
        // That is why Play Store says "offline" and GMS Settings never finishes: both need an OAuth
        // token for the user's account. The PHONE can mint one — it is signed into that account with
        // real GMS. Ask it (read-only, user-pinned account) before trying anything virtual.
        VirtualMicroGClient.authBridgeInFlight = true
        try {
        if (HostAccountBridge.isEnabled(applicationContext)) {
            val preferred = HostAccountBridge.getPinnedAccount(applicationContext)
                ?: HostAccountBridge.probe(applicationContext).accounts.firstOrNull()
            if (!preferred.isNullOrBlank()) {
                val bridged = HostAccountBridge.fetchToken(
                    applicationContext,
                    preferred,
                    authTokenType,
                    timeoutMs = AUTH_MINT_TIMEOUT_MS,
                )
                if (!bridged.token.isNullOrBlank()) {
                    VirtualAccountManager.setAuthToken(account.name, account.type, authTokenType, bridged.token)
                    VirtualSpaceDebugger.log(
                        "VGMS_AUTH",
                        "v2.14: host bridge minted a real token for ${account.name} " +
                            "(type=$authTokenType, len=${bridged.token.length}) — phone-side, not reflective",
                        applicationContext,
                    )
                    return Bundle().apply {
                        putString(AccountManager.KEY_ACCOUNT_NAME, account.name)
                        putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                        putString(AccountManager.KEY_AUTHTOKEN, bridged.token)
                    }
                }
                VirtualSpaceDebugger.warn(
                    "VGMS_AUTH",
                    "v2.14: host bridge had no token for $preferred ($authTokenType): ${bridged.problem}",
                    applicationContext,
                )
            }
        }

        // 1. Primary path: Direct microG org.microg.gms.auth.AuthManager invocation
        if (gmsGuest != null) {
            val directToken = mintTokenViaMicroGAuthManager(
                gmsGuest = gmsGuest,
                account = account,
                callerPkg = effectivePkg,
                service = authTokenType,
                includeEmail = false,
                includeProfile = false,
                forceRefresh = false,
                nonce = "",
            )
            if (!directToken.auth.isNullOrBlank()) {
                VirtualAccountManager.setAuthToken(account.name, account.type, authTokenType, directToken.auth)
                VirtualSpaceDebugger.log(
                    "VGMS_AUTH",
                    "Minted real microG AuthManager token for ${account.name} (pkg=$effectivePkg, type=$authTokenType, len=${directToken.auth.length})",
                    applicationContext,
                )
                return Bundle().apply {
                    putString(AccountManager.KEY_ACCOUNT_NAME, account.name)
                    putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                    putString(AccountManager.KEY_AUTHTOKEN, directToken.auth)
                }
            }
            if (directToken.errorDetail.isNotBlank()) {
                VirtualSpaceDebugger.warn(
                    "VGMS_AUTH",
                    "AuthManager($effectivePkg, $authTokenType) returned no token: ${directToken.errorDetail}",
                    applicationContext,
                )
            }
        }

        // 2. Fallback path: Invoke GoogleLoginService's AbstractAccountAuthenticator directly
        val authIntent = Intent("android.accounts.AccountAuthenticator").setPackage(VirtualMicroGClient.PKG_GMS)
        val resolved = resolveHostedService(VirtualMicroGClient.PKG_GMS, authIntent) ?: return null
        val (resolvedGms, si) = resolved

        val authBinder = runOnMainBlocking(timeoutMs = AUTH_MAIN_HOP_TIMEOUT_MS) {
            val entry = getOrCreateHostedServiceOnMain(resolvedGms, si.name) ?: return@runOnMainBlocking null
            runCatching { entry.service.onBind(authIntent) }.getOrNull()
        } ?: return null

        val opts = Bundle(options ?: Bundle()).apply {
            if (getString("androidPackageName").isNullOrBlank()) {
                putString("androidPackageName", effectivePkg)
            }
            if (!containsKey("callerUid")) putInt("callerUid", Process.myUid())
            if (!containsKey("callerPid")) putInt("callerPid", Process.myPid())
        }

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Bundle?>(null)

        runCatching {
            val respIface = Class.forName("android.accounts.IAccountAuthenticatorResponse")
            val respProxy = Proxy.newProxyInstance(
                respIface.classLoader,
                arrayOf(respIface),
            ) { _, method, args ->
                when (method.name) {
                    "onResult" -> {
                        val b = args?.firstOrNull() as? Bundle
                        resultRef.set(b)
                        val minted = b?.getString(AccountManager.KEY_AUTHTOKEN)
                        if (!minted.isNullOrBlank()) {
                            VirtualAccountManager.setAuthToken(account.name, account.type, authTokenType, minted)
                            VirtualSpaceDebugger.log(
                                "VGMS_AUTH",
                                "Minted & cached real microG auth token for ${account.name} (type=$authTokenType)",
                                applicationContext,
                            )
                        }
                        latch.countDown()
                    }
                    "onError" -> {
                        val code = args?.getOrNull(0)
                        val msg = args?.getOrNull(1)
                        VirtualSpaceDebugger.warn("VGMS_AUTH", "Authenticator onError($code, $msg) for $authTokenType", applicationContext)
                        latch.countDown()
                    }
                    "onRequestContinued" -> Unit
                }
                null
            }

            // Prefer calling outer AbstractAccountAuthenticator directly (bypasses Transport.checkBinderPermission)
            val outerAuthenticator = VirtualSpaceReflect.getField(authBinder, "this\$0")
            if (outerAuthenticator != null) {
                val respObjCls = Class.forName("android.accounts.AccountAuthenticatorResponse")
                val respCtor = respObjCls.getDeclaredConstructor(respIface).apply { isAccessible = true }
                val respObj = respCtor.newInstance(respProxy)
                val mDirect = outerAuthenticator.javaClass.methods.firstOrNull {
                    it.name == "getAuthToken" && it.parameterTypes.size == 4
                }
                if (mDirect != null) {
                    val directBundle = mDirect.invoke(outerAuthenticator, respObj, account, authTokenType, opts) as? Bundle
                    if (directBundle != null) {
                        val minted = directBundle.getString(AccountManager.KEY_AUTHTOKEN)
                        if (!minted.isNullOrBlank()) {
                            VirtualAccountManager.setAuthToken(account.name, account.type, authTokenType, minted)
                            VirtualSpaceDebugger.log(
                                "VGMS_AUTH",
                                "Minted via AbstractAccountAuthenticator for ${account.name} (type=$authTokenType)",
                                applicationContext,
                            )
                        }
                        return directBundle
                    }
                }
            }

            val stubCls = Class.forName("android.accounts.IAccountAuthenticator\$Stub")
            val asIface = VirtualSpaceReflect.findMethod(stubCls, "asInterface", IBinder::class.java)
            val authenticator = VirtualSpaceReflect.invoke(null, asIface, authBinder) ?: return null
            val mGetToken = authenticator.javaClass.methods.firstOrNull {
                it.name == "getAuthToken" && it.parameterTypes.size == 4
            } ?: return null
            mGetToken.invoke(authenticator, respProxy, account, authTokenType, opts)
            // v2.14: this used to wait 15 SECONDS. Two of these in a row is longer than Android's
            // 15 s input-dispatch timeout, which is exactly how Gmail ended up ANR'd at 13:49:53:
            //   MailActivityGmail is not responding. Waited 15001ms for FocusEvent(hasFocus=true)
            // A token we cannot mint in a couple of seconds is not going to arrive.
            latch.await(AUTH_MINT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.onFailure { err ->
            val root = VirtualSpaceDebugger.rootCause(err)
            VirtualSpaceDebugger.warn(
                "VGMS_AUTH",
                "fetchAuthTokenFromMicroG($authTokenType, pkg=$effectivePkg) failed: ${root.javaClass.simpleName}: ${root.message}",
                applicationContext,
            )
        }
        return resultRef.get()
        } finally {
            VirtualMicroGClient.authBridgeInFlight = false
        }
    }

    private fun resolveAuthCallerPackage(
        authTokenType: String,
        options: Bundle?,
        callerPkgHint: String,
    ): String {
        val fromOpts = options?.getString("androidPackageName")?.trim().orEmpty()
        if (fromOpts.isNotBlank() && fromOpts != VirtualSpaceRuntime.hostPackageName) return fromOpts
        if (authTokenType.contains("googleplay", ignoreCase = true) ||
            authTokenType.equals("androidmarket", ignoreCase = true) ||
            authTokenType.contains("finsky", ignoreCase = true)
        ) {
            return VirtualMicroGClient.PKG_VENDING
        }
        if (callerPkgHint.isNotBlank() && callerPkgHint != VirtualSpaceRuntime.hostPackageName) return callerPkgHint
        val last = VirtualSpaceRuntime.lastBridgeCallerPkg
        if (last.isNotBlank() && last != VirtualSpaceRuntime.hostPackageName) return last
        return VirtualMicroGClient.PKG_GMS
    }

    private data class MicroGAuthMintResult(
        val auth: String? = null,
        val expiry: Long = -1L,
        val grantedScopes: String? = null,
        val accountId: String? = null,
        val issueAdvice: String? = null,
        val errorDetail: String = "",
    )

    /**
     * Invokes `org.microg.gms.auth.AuthManager(gmsCtx, account.name, callerPkg, service)` inside
     * VM `microG Services`'s ClassLoader with `isPermitted = true` to mint real Google OAuth2,
     * Play Store (`googleplay`), JWT ID Token (`audience:server:client_id:...`), or Server Auth Code
     * tokens using the account's saved master token in [VirtualAccountManager].
     */
    @SuppressLint("PrivateApi")
    private fun mintTokenViaMicroGAuthManager(
        gmsGuest: VirtualSpaceRuntime.LoadedGuestApp,
        account: Account,
        callerPkg: String,
        service: String,
        includeEmail: Boolean,
        includeProfile: Boolean,
        forceRefresh: Boolean,
        nonce: String,
        includeGrantedScopes: String? = null,
        oauth2Prompt: String? = null,
        itCaveatTypes: String? = null,
    ): MicroGAuthMintResult {
        val prevCl = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = gmsGuest.classLoader
        return try {
            val gmsCtx: Context = gmsGuest.application ?: applicationContext
            // paradox-vm-2: the back-end may be genuine GMS pulled from the host device rather than
            // microG, in which case `org.microg.gms.auth.AuthManager` does not exist. Detect that
            // deliberately and return a named, non-throwing failure: real GoogleAuthUtil cannot be
            // driven reflectively the way microG's AuthManager can, so the honest answer is "this
            // back-end cannot mint here", not a classloader stack trace.
            val authMgrCls = runCatching { gmsGuest.classLoader.loadClass("org.microg.gms.auth.AuthManager") }
                .getOrElse {
                    return MicroGAuthMintResult(
                        errorDetail = "back-end '${gmsGuest.packageName}' has no org.microg.gms.auth.AuthManager " +
                            "(device-GMS back-end): token minting goes through Google's own account " +
                            "machinery, which the VM cannot drive reflectively",
                    )
                }
            val ctor = authMgrCls.getConstructor(
                Context::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
            )
            val am = ctor.newInstance(gmsCtx, account.name, callerPkg, service)
            VirtualSpaceReflect.findMethod(authMgrCls, "setAccountType", String::class.java)?.let {
                it.invoke(am, account.type)
            }
            if (includeEmail) VirtualSpaceReflect.setField(am, "includeEmail", "1")
            if (includeProfile) VirtualSpaceReflect.setField(am, "includeProfile", "1")
            if (includeGrantedScopes != null) VirtualSpaceReflect.setField(am, "includeGrantedScopes", includeGrantedScopes)
            if (forceRefresh) VirtualSpaceReflect.setField(am, "forceRefreshToken", true)
            if (oauth2Prompt != null) {
                VirtualSpaceReflect.findMethod(authMgrCls, "setOauth2Prompt", String::class.java)?.invoke(am, oauth2Prompt)
            }
            if (itCaveatTypes != null) {
                VirtualSpaceReflect.findMethod(authMgrCls, "setItCaveatTypes", String::class.java)?.invoke(am, itCaveatTypes)
            }
            if (nonce.isNotBlank()) {
                runCatching {
                    val encodedOpts = buildMicroGNonceRequestOptions(gmsGuest.classLoader, nonce)
                    if (!encodedOpts.isNullOrBlank()) {
                        VirtualSpaceReflect.findMethod(authMgrCls, "setTokenRequestOptions", String::class.java)?.invoke(am, encodedOpts)
                    }
                }
            }
            // Pre-authorize this VM app inside VirtualAccountManager so AuthManager.requestAuth()
            // returns the real Google token instead of null/AskPermissionActivity!
            VirtualSpaceReflect.findMethod(authMgrCls, "setPermitted", Boolean::class.javaPrimitiveType!!)?.invoke(am, true)

            val mReq = VirtualSpaceReflect.findMethod(authMgrCls, "requestAuth", Boolean::class.javaPrimitiveType!!)
                ?: return MicroGAuthMintResult(errorDetail = "AuthManager.requestAuth(boolean) not found")
            val resp = mReq.invoke(am, true)
                ?: return MicroGAuthMintResult(errorDetail = "AuthManager.requestAuth returned null")

            val auth = VirtualSpaceReflect.getField(resp, "auth") as? String
            val expiry = (VirtualSpaceReflect.getField(resp, "expiry") as? Number)?.toLong() ?: -1L
            val granted = VirtualSpaceReflect.getField(resp, "grantedScopes") as? String
            val accId = (VirtualSpaceReflect.getField(resp, "accountId") as? String)
                ?: runCatching {
                    VirtualSpaceReflect.findMethod(authMgrCls, "getUserData", String::class.java)
                        ?.invoke(am, "GoogleUserId") as? String
                }.getOrNull()
            val advice = VirtualSpaceReflect.getField(resp, "issueAdvice") as? String
            val errDetail = if (auth.isNullOrBlank()) "issueAdvice=$advice" else ""
            MicroGAuthMintResult(
                auth = auth,
                expiry = expiry,
                grantedScopes = granted,
                accountId = accId,
                issueAdvice = advice,
                errorDetail = errDetail,
            )
        } catch (t: Throwable) {
            val root = VirtualSpaceDebugger.rootCause(t)
            MicroGAuthMintResult(errorDetail = "${root.javaClass.simpleName}: ${root.message}")
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }
    }

    private fun buildMicroGNonceRequestOptions(cl: ClassLoader, nonce: String): String? = runCatching {
        val nwCls = cl.loadClass("org.microg.gms.auth.NonceWrapper\$Builder")
        val nwBuilder = nwCls.getDeclaredConstructor().newInstance()
        nwCls.getMethod("nonce", String::class.java).invoke(nwBuilder, nonce)
        val nw = nwCls.getMethod("build").invoke(nwBuilder)

        val roCls = cl.loadClass("org.microg.gms.auth.RequestOptions\$Builder")
        val roBuilder = roCls.getDeclaredConstructor().newInstance()
        roCls.getMethod("remote", Int::class.javaObjectType).invoke(roBuilder, 1)
        roCls.getMethod("version", Int::class.javaObjectType).invoke(roBuilder, 6)
        roCls.getMethod("nonceWrapper", nw.javaClass).invoke(roBuilder, nw)
        val ro = roCls.getMethod("build").invoke(roBuilder)
        val bytes = ro.javaClass.getMethod("encode").invoke(ro) as ByteArray
        Base64.encodeToString(bytes, Base64.DEFAULT)
    }.getOrNull()

    /**
     * Milestone 17: Handles `TX_GOOGLE_SIGN_IN` from both `VirtualAccountPickerActivity` (classic
     * `GoogleSignInClient` / `SignInHubActivity` — Qwen Studio) and `ICredentialManager`
     * (`GetGoogleIdOption` — DeepSeek & Qwen Studio). Mints authentic Google OAuth2 access tokens,
     * JWT ID tokens, and Server Auth Codes through VM `microG Services` (`AuthManager`) and
     * builds a full `GoogleSignInAccount` + `SignInAccount` result Bundle.
     */
    @SuppressLint("PrivateApi")
    private fun handleGoogleSignIn(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        account: Account,
        serverClientId: String,
        scopesCsv: String,
        requestIdToken: Boolean,
        requestServerAuthCode: Boolean,
        forceRefreshToken: Boolean,
        nonce: String,
        configBytes: ByteArray?,
        reply: Parcel?,
    ) {
        // Offload to authWorker to avoid NetworkOnMainThreadException on Binder thread.
        // The reply parcel must be written on the background thread after minting completes.
        authWorker.execute {
            // Create a local reply parcel that we can write to from the background thread
            val replyParcel = Parcel.obtain()
            try {
                handleGoogleSignInInternal(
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
                    configBytes = configBytes,
                    reply = replyParcel,
                )
                // Write the result back to the original reply parcel
                replyParcel.setDataPosition(0)
                reply?.writeNoException()
                reply?.appendFrom(replyParcel, 0, replyParcel.dataSize())
            } catch (t: Throwable) {
                val root = VirtualSpaceDebugger.rootCause(t)
                VirtualSpaceDebugger.warn("VGMS_SIGNIN", "Google Sign-In failed for $callerPkg (${account.name}): ${root.javaClass.simpleName}: ${root.message}", applicationContext)
                reply?.writeNoException()
                reply?.writeInt(0)
                reply?.writeString(account.name)
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeString("")
                reply?.writeByteArray(null)
                reply?.writeString("${root.javaClass.simpleName}: ${root.message}")
            } finally {
                replyParcel.recycle()
            }
        }
    }

    /** Internal implementation running on authWorker background thread. */
    @SuppressLint("PrivateApi")
    private fun handleGoogleSignInInternal(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        account: Account,
        serverClientId: String,
        scopesCsv: String,
        requestIdToken: Boolean,
        requestServerAuthCode: Boolean,
        forceRefreshToken: Boolean,
        nonce: String,
        configBytes: ByteArray?,
        reply: Parcel?,
    ) {
        ensureVmMicroGLoaded(vmId)
        registerCaller(vmId, callerPkg, callerApk)

        fun writeError(msg: String) {
            reply?.writeNoException()
            reply?.writeInt(0)
            reply?.writeString(account.name)
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeString("")
            reply?.writeByteArray(null)
            reply?.writeString(msg)
        }

        val gmsGuest = VirtualSpaceRuntime.companionPackages[VirtualMicroGClient.PKG_GMS]
        if (gmsGuest == null) {
            writeError("microG Services is not installed inside this VM")
            return
        }

        val prevCl = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = gmsGuest.classLoader
        try {
            var effectivePkg = callerPkg
            var effServerClientId = serverClientId
            var effRequestIdToken = requestIdToken
            var effRequestServerAuthCode = requestServerAuthCode
            var effForceRefresh = forceRefreshToken
            val effScopes = LinkedHashSet<String>()
            scopesCsv.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { effScopes += it }

            // Unmarshal SignInConfiguration (from SignInHubActivity) using microG's ClassLoader if supplied
            if (configBytes != null && configBytes.isNotEmpty()) {
                runCatching {
                    val p = Parcel.obtain()
                    try {
                        p.unmarshall(configBytes, 0, configBytes.size)
                        p.setDataPosition(0)
                        val cfgCls = gmsGuest.classLoader.loadClass("com.google.android.gms.auth.api.signin.internal.SignInConfiguration")
                        val creator = cfgCls.getField("CREATOR").get(null) as Parcelable.Creator<*>
                        val cfg = creator.createFromParcel(p)
                        val cfgPkg = (VirtualSpaceReflect.findMethod(cfgCls, "getPackageName")?.invoke(cfg) as? String)
                            ?: (VirtualSpaceReflect.getField(cfg, "packageName") as? String)
                        if (!cfgPkg.isNullOrBlank()) effectivePkg = cfgPkg
                        val gso = VirtualSpaceReflect.findMethod(cfgCls, "getOptions")?.invoke(cfg)
                            ?: VirtualSpaceReflect.getField(cfg, "options")
                        if (gso != null) {
                            val gsoCls = gso.javaClass
                            (VirtualSpaceReflect.findMethod(gsoCls, "getServerClientId")?.invoke(gso) as? String)
                                ?.takeIf { it.isNotBlank() }?.let { effServerClientId = it }
                            (VirtualSpaceReflect.findMethod(gsoCls, "isIdTokenRequested")?.invoke(gso) as? Boolean)
                                ?.let { effRequestIdToken = it }
                            (VirtualSpaceReflect.findMethod(gsoCls, "isServerAuthCodeRequested")?.invoke(gso) as? Boolean)
                                ?.let { effRequestServerAuthCode = it }
                            (VirtualSpaceReflect.findMethod(gsoCls, "isForceCodeForRefreshToken")?.invoke(gso) as? Boolean)
                                ?.let { effForceRefresh = it }
                            val rawScopes = VirtualSpaceReflect.findMethod(gsoCls, "getScopes")?.invoke(gso) as? Collection<*>
                            if (!rawScopes.isNullOrEmpty()) {
                                effScopes.clear()
                                for (sc in rawScopes) {
                                    val uri = sc?.let {
                                        VirtualSpaceReflect.findMethod(it.javaClass, "getScopeUri")?.invoke(it) as? String
                                    } ?: sc?.toString()
                                    if (!uri.isNullOrBlank()) effScopes += uri
                                }
                            }
                        }
                    } finally {
                        p.recycle()
                    }
                }.onFailure { err ->
                    val root = VirtualSpaceDebugger.rootCause(err)
                    VirtualSpaceDebugger.warn("VGMS_SIGNIN", "Could not parse SignInConfiguration parcel: ${root.javaClass.simpleName}: ${root.message}", applicationContext)
                }
            }

            if (effScopes.isEmpty()) {
                effScopes += listOf("openid", "email", "profile")
            }
            val sortedScopes = effScopes.sorted()
            val scopesJoined = sortedScopes.joinToString(" ")
            val includeEmail = sortedScopes.any { it == "email" || it.contains("userinfo.email") } || effRequestIdToken
            val includeProfile = sortedScopes.any { it == "profile" || it.contains("userinfo.profile") } || effRequestIdToken

            // m34: mark persistent microG consent INSIDE microG's own storage (exact
            // games_lite/games service keys its GamesConnect isPermitted check uses — the
            // combined-scopes key the mint wrote never matched!) and register the Play Games
            // default account so microG's own autoSelectLogin can answer as backup.
            markMicroGConsentAndDefaultAccount(gmsGuest, account, effectivePkg)

            // 1. Mint OAuth2 access token (grants app permission on Google's side too)
            val oauthRes = mintTokenViaMicroGAuthManager(
                gmsGuest = gmsGuest,
                account = account,
                callerPkg = effectivePkg,
                service = "oauth2:$scopesJoined",
                includeEmail = includeEmail,
                includeProfile = includeProfile,
                forceRefresh = false,
                nonce = "",
                includeGrantedScopes = "1",
            )

            // 2. Mint real Google JWT ID Token if requested (Qwen Studio / DeepSeek / Firebase Auth!)
            var idTokenRes: MicroGAuthMintResult? = null
            if (effRequestIdToken && effServerClientId.isNotBlank()) {
                idTokenRes = mintTokenViaMicroGAuthManager(
                    gmsGuest = gmsGuest,
                    account = account,
                    callerPkg = effectivePkg,
                    service = "audience:server:client_id:$effServerClientId",
                    includeEmail = includeEmail,
                    includeProfile = includeProfile,
                    forceRefresh = false,
                    nonce = nonce,
                    includeGrantedScopes = "0",
                )
            }

            // 3. Mint real OAuth2 Server Auth Code if requested
            var serverCodeRes: MicroGAuthMintResult? = null
            if (effRequestServerAuthCode && effServerClientId.isNotBlank()) {
                serverCodeRes = mintTokenViaMicroGAuthManager(
                    gmsGuest = gmsGuest,
                    account = account,
                    callerPkg = effectivePkg,
                    service = "oauth2:server:client_id:$effServerClientId:api_scope:$scopesJoined",
                    includeEmail = includeEmail,
                    includeProfile = includeProfile,
                    forceRefresh = true,
                    nonce = "",
                    includeGrantedScopes = "1",
                    oauth2Prompt = if (effForceRefresh) "consent" else "auto",
                    itCaveatTypes = "2",
                )
            }

            val accessToken = oauthRes.auth.orEmpty()
            val idToken = idTokenRes?.auth.orEmpty()
            val serverAuthCode = serverCodeRes?.auth.orEmpty()

            if (accessToken.isBlank() && idToken.isBlank() && serverAuthCode.isBlank()) {
                val detail = listOf(oauthRes.errorDetail, idTokenRes?.errorDetail.orEmpty(), serverCodeRes?.errorDetail.orEmpty())
                    .filter { it.isNotBlank() }
                    .joinToString(" | ")
                    .ifBlank { "microG returned empty tokens" }
                VirtualSpaceDebugger.warn("VGMS_SIGNIN", "Google Sign-In failed for $effectivePkg (${account.name}): $detail", applicationContext)
                writeError(detail)
                return
            }

            // m34: arm the GamesConnect stub for this caller (fresh 30-min window)
            if (accessToken.isNotBlank() || idToken.isNotBlank()) {
                gamesConnectPrimedPkgs[effectivePkg] = System.currentTimeMillis()
                VirtualSpaceDebugger.log(
                    "VGMS_SIGNIN",
                    "m34: Games auth primed for $effectivePkg idTokenLen=${idToken.length} accessTokenLen=${accessToken.length} (GamesConnect stub armed)",
                    applicationContext,
                )
                // m35: complete any sign-in the SDK started before priming — deliver the captured
                // async onSignIn(SUCCESS) NOW (real-Play semantics; never inline in a transaction).
                drainPendingGamesConnectCallback(effectivePkg)
            }

            // 4. Extract Google profile claims from JWT payload + VirtualAccountManager + microG People DB
            val jwtClaims = parseJwtClaims(idToken)
            val googleUserId = oauthRes.accountId
                ?: idTokenRes?.accountId
                ?: VirtualAccountManager.getUserData(account.name, account.type, "GoogleUserId")
                ?: jwtClaims["sub"]
                ?: ""
            var displayName = jwtClaims["name"].orEmpty()
            var givenName = jwtClaims["given_name"].orEmpty()
            var familyName = jwtClaims["family_name"].orEmpty()
            var photoUrl = jwtClaims["picture"].orEmpty()

            // Supplement from microG PeopleManager DB when available
            runCatching {
                val gmsCtx: Context = gmsGuest.application ?: applicationContext
                val dbCls = gmsGuest.classLoader.loadClass("org.microg.gms.people.DatabaseHelper")
                val db = dbCls.getConstructor(Context::class.java).newInstance(gmsCtx)
                val cursor = dbCls.getMethod("getOwner", String::class.java).invoke(db, account.name) as? android.database.Cursor
                try {
                    if (cursor != null && cursor.moveToNext()) {
                        fun col(name: String): String = cursor.getColumnIndex(name).takeIf { it >= 0 }?.let { cursor.getString(it) }.orEmpty()
                        if (givenName.isBlank()) givenName = col("given_name")
                        if (familyName.isBlank()) familyName = col("family_name")
                        if (displayName.isBlank()) displayName = col("display_name")
                        if (photoUrl.isBlank()) photoUrl = col("avatar")
                    }
                } finally {
                    cursor?.close()
                    runCatching { dbCls.getMethod("close").invoke(db) }
                }
            }

            val grantedScopesStr = oauthRes.grantedScopes
                ?: idTokenRes?.grantedScopes
                ?: serverCodeRes?.grantedScopes
                ?: scopesJoined
            val grantedScopeList = grantedScopesStr.split(' ').map { it.trim() }.filter { it.isNotEmpty() }
            val expirySec = listOf(oauthRes.expiry, idTokenRes?.expiry ?: -1L)
                .filter { it > 0L }
                .minOrNull()
                ?: (System.currentTimeMillis() / 1000L + 3600L)

            // 5. Build authentic microG GoogleSignIn result Bundle bytes for SignInHubActivity
            val extrasBytes = buildGoogleSignInResultExtrasBytes(
                gmsCl = gmsGuest.classLoader,
                account = account,
                callerPkg = effectivePkg,
                googleUserId = googleUserId,
                idToken = idToken.ifBlank { null },
                accessToken = accessToken.ifBlank { null },
                serverAuthCode = serverAuthCode.ifBlank { null },
                displayName = displayName.ifBlank { null },
                givenName = givenName.ifBlank { null },
                familyName = familyName.ifBlank { null },
                photoUrl = photoUrl.ifBlank { null },
                expirySec = expirySec,
                grantedScopes = grantedScopeList,
            )

            VirtualSpaceDebugger.log(
                "VGMS_SIGNIN",
                "Google Sign-In SUCCESS for $effectivePkg (${account.name}, idToken=${idToken.isNotBlank()}, accessToken=${accessToken.isNotBlank()}, authCode=${serverAuthCode.isNotBlank()}, extrasBytes=${extrasBytes?.size ?: 0})",
                applicationContext,
            )

            reply?.writeNoException()
            reply?.writeInt(1)
            reply?.writeString(account.name)
            reply?.writeString(idToken)
            reply?.writeString(accessToken)
            reply?.writeString(serverAuthCode)
            reply?.writeString(googleUserId)
            reply?.writeString(displayName)
            reply?.writeString(givenName)
            reply?.writeString(familyName)
            reply?.writeString(photoUrl)
            reply?.writeByteArray(extrasBytes)
            reply?.writeString("")
        } catch (t: Throwable) {
            val root = VirtualSpaceDebugger.rootCause(t)
            VirtualSpaceDebugger.warn("VGMS_SIGNIN", "handleGoogleSignIn($callerPkg) crashed: ${root.javaClass.simpleName}: ${root.message}", applicationContext)
            writeError("${root.javaClass.simpleName}: ${root.message}")
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }
    }

    /**
     * Constructs the exact `GoogleSignInAccount`, `SignInAccount`, `Status`, `AuthorizationResult`,
     * and `SignInCredential` extras that `SignInHubActivity` reads from `onActivityResult`,
     * marshaled as a `Bundle` byte array so it crosses Binder IPC losslessly!
     */
    private fun buildGoogleSignInResultExtrasBytes(
        gmsCl: ClassLoader,
        account: Account,
        callerPkg: String,
        googleUserId: String,
        idToken: String?,
        accessToken: String?,
        serverAuthCode: String?,
        displayName: String?,
        givenName: String?,
        familyName: String?,
        photoUrl: String?,
        expirySec: Long,
        grantedScopes: List<String>,
    ): ByteArray? = runCatching {
        val scopeCls = gmsCl.loadClass("com.google.android.gms.common.api.Scope")
        val scopeCtor = scopeCls.getConstructor(String::class.java)
        val scopeSet = LinkedHashSet<Any>()
        for (s in grantedScopes) scopeSet += scopeCtor.newInstance(s)

        val obfuscatedId = MessageDigest.getInstance("MD5")
            .digest("$googleUserId:$callerPkg".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(Locale.US, it) }

        val gsaCls = gmsCl.loadClass("com.google.android.gms.auth.api.signin.GoogleSignInAccount")
        val gsaCtor = gsaCls.constructors.firstOrNull { it.parameterTypes.size == 11 }
            ?: return@runCatching null
        val gsa = gsaCtor.newInstance(
            googleUserId.ifBlank { null },
            idToken,
            account.name,
            displayName,
            photoUrl?.let { Uri.parse(it) },
            serverAuthCode,
            expirySec,
            obfuscatedId,
            scopeSet,
            givenName,
            familyName,
        ) as Parcelable

        val statusCls = gmsCl.loadClass("com.google.android.gms.common.api.Status")
        val statusSuccess = statusCls.getConstructor(Int::class.javaPrimitiveType, String::class.java)
            .newInstance(0, null) as Parcelable

        val bundle = Bundle()
        bundle.putParcelable("googleSignInStatus", statusSuccess)
        bundle.putParcelable("googleSignInAccount", gsa)

        // SignInAccount ("signInAccount") — primary Parcelable read by SignInHubActivity!
        runCatching {
            val siaCls = gmsCl.loadClass("com.google.android.gms.auth.api.signin.SignInAccount")
            val sia = siaCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as Parcelable
            VirtualSpaceReflect.setField(sia, "email", account.name)
            VirtualSpaceReflect.setField(sia, "googleSignInAccount", gsa)
            VirtualSpaceReflect.setField(sia, "userId", googleUserId.ifBlank { account.name })
            bundle.putParcelable("signInAccount", sia)
        }

        // SafeParcelableSerializer extras for Identity / AuthorizationResult / SignInCredential
        runCatching {
            val serCls = gmsCl.loadClass("com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer")
            val serMethod = serCls.methods.firstOrNull { it.name == "serializeToBytes" && it.parameterTypes.size == 1 }
            if (serMethod != null) {
                val statusBytes = serMethod.invoke(null, statusSuccess) as? ByteArray
                if (statusBytes != null) bundle.putByteArray("status", statusBytes)

                runCatching {
                    val authResCls = gmsCl.loadClass("com.google.android.gms.auth.api.identity.AuthorizationResult")
                    val authResCtor = authResCls.constructors.firstOrNull { it.parameterTypes.size == 6 }
                    if (authResCtor != null) {
                        val authRes = authResCtor.newInstance(
                            serverAuthCode,
                            accessToken,
                            idToken,
                            grantedScopes,
                            gsa,
                            null,
                        )
                        val bytes = serMethod.invoke(null, authRes) as? ByteArray
                        if (bytes != null) bundle.putByteArray("googleSignInAuthorizationResult", bytes)
                    }
                }

                runCatching {
                    val credCls = gmsCl.loadClass("com.google.android.gms.auth.api.identity.SignInCredential")
                    val credCtor = credCls.constructors.firstOrNull { it.parameterTypes.size == 9 }
                    if (credCtor != null) {
                        val cred = credCtor.newInstance(
                            account.name,
                            displayName,
                            familyName,
                            givenName,
                            photoUrl?.let { Uri.parse(it) },
                            null,
                            idToken,
                            null,
                            null,
                        )
                        val bytes = serMethod.invoke(null, cred) as? ByteArray
                        if (bytes != null) bundle.putByteArray("sign_in_credential", bytes)
                    }
                }
            }
        }

        val p = Parcel.obtain()
        try {
            p.writeBundle(bundle)
            p.marshall()
        } finally {
            p.recycle()
        }
    }.onFailure { err ->
        val root = VirtualSpaceDebugger.rootCause(err)
        VirtualSpaceDebugger.warn("VGMS_SIGNIN", "buildGoogleSignInResultExtrasBytes error: ${root.javaClass.simpleName}: ${root.message}", applicationContext)
    }.getOrNull()

    companion object {
        /**
         * Pure JVM-testable JWT payload decoder (extracts standard Google ID Token claims such as
         * `sub`, `email`, `name`, `given_name`, `family_name`, `picture` without external deps).
         */
        internal fun parseJwtClaims(jwt: String?): Map<String, String> {
            if (jwt.isNullOrBlank()) return emptyMap()
            val parts = jwt.split('.')
            if (parts.size < 2) return emptyMap()
            return runCatching {
                val b64 = parts[1].replace('-', '+').replace('_', '/')
                val padded = when (b64.length % 4) {
                    2 -> "$b64=="
                    3 -> "$b64="
                    else -> b64
                }
                val jsonBytes = java.util.Base64.getDecoder().decode(padded)
                val obj = Json.parseToJsonElement(String(jsonBytes, Charsets.UTF_8)) as? JsonObject
                    ?: return emptyMap()
                val out = LinkedHashMap<String, String>()
                for ((k, elem) in obj) {
                    val prim = elem as? JsonPrimitive ?: continue
                    val v = prim.contentOrNull
                    if (prim.isString && !v.isNullOrBlank()) out[k] = v
                }
                out
            }.getOrDefault(emptyMap())
        }
    }

    @SuppressLint("PrivateApi")
    private fun getOrCreateHostedServiceOnMain(
        guest: VirtualSpaceRuntime.LoadedGuestApp,
        className: String,
    ): HostedServiceEntry? {
        val key = "${guest.packageName}/$className"
        hostedServices[key]?.let { return it }
        return runCatching {
            val prevCl = Thread.currentThread().contextClassLoader
            Thread.currentThread().contextClassLoader = guest.classLoader
            try {
                val cls = guest.classLoader.loadClass(className)
                val svc = cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as? Service
                    ?: return null

                val atClass = Class.forName("android.app.ActivityThread")
                val activityThread = VirtualSpaceReflect.invoke(
                    null,
                    VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"),
                )
                val ctxImplCls = Class.forName("android.app.ContextImpl")
                val createAppCtx = VirtualSpaceReflect.findMethod(
                    ctxImplCls,
                    "createAppContext",
                    atClass,
                    guest.loadedApk.javaClass,
                )
                val svcCtx = (if (activityThread != null && createAppCtx != null) {
                    runCatching { VirtualSpaceReflect.invoke(null, createAppCtx, activityThread, guest.loadedApk) as? Context }.getOrNull()
                } else null) ?: guest.application?.baseContext ?: applicationContext
                VirtualSpaceRuntime.sanitizeContext(svcCtx, guest.packageName)

                val token = Binder()
                val amProxy = runCatching {
                    val amCls = Class.forName("android.app.ActivityManager")
                    VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(amCls, "getService"))
                }.getOrNull()

                val attachMethod = Service::class.java.declaredMethods.firstOrNull {
                    it.name == "attach" && it.parameterTypes.size == 6
                }?.apply { isAccessible = true }
                if (attachMethod != null && activityThread != null) {
                    attachMethod.invoke(svc, svcCtx, activityThread, className, token, guest.application, amProxy)
                } else {
                    val attachBase = VirtualSpaceReflect.findMethod(android.content.ContextWrapper::class.java, "attachBaseContext", Context::class.java)
                    VirtualSpaceReflect.invoke(svc, attachBase, svcCtx)
                }

                val entry = HostedServiceEntry(guest.packageName, className, token, svc)
                hostedServices[key] = entry
                svc.onCreate()
                VirtualSpaceDebugger.log("VGMS_HOST", "Created hosted microG Service: $key", applicationContext)
                entry
            } finally {
                Thread.currentThread().contextClassLoader = prevCl
            }
        }.onFailure { err ->
            VirtualSpaceDebugger.warn("VGMS_HOST", "Failed creating $key: ${err.javaClass.simpleName}: ${err.message}", applicationContext)
        }.getOrNull()
    }

    /**
     * v2.14: budget for a single token-mint attempt. Bounded on purpose — every caller of this path
     * is one an app may be waiting on with a UI thread.
     */
    private val AUTH_MINT_TIMEOUT_MS = 2_500L
    private val AUTH_MAIN_HOP_TIMEOUT_MS = 1_500L

    private fun <T> runOnMainBlocking(timeoutMs: Long, block: () -> T?): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val latch = CountDownLatch(1)
        val ref = AtomicReference<T?>(null)
        mainHandler.post {
            try {
                ref.set(block())
            } finally {
                latch.countDown()
            }
        }
        val completed = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed) {
            VirtualSpaceDebugger.warn("VGMS_HOST", "runOnMainBlocking timed out after ${timeoutMs}ms!", applicationContext)
        }
        return ref.get()
    }

    /**
     * Milestone 18: Forces AIDL `Stub.asInterface(binder)` inside `:vgms` to treat an in-process
     * microG companion Service (especially `DroidGuardService`, which runs in `:unstable` in real
     * microG) as a remote BinderProxy rather than executing synchronously on `:vgms` main thread.
     * Uses `Parcel.appendFrom` (supports embedded `IBinder` callbacks like `IGmsCallbacks`!) and
     * dispatches off-main with a strict timeout so `:vgms` main looper can NEVER deadlock.
     */
    private inner class OffMainBinderWrapper(
        private val target: IBinder,
        private val svcLabel: String,
        private val fallbackDescriptor: String = "",
    ) : Binder() {
        override fun queryLocalInterface(descriptor: String): IInterface? = null

        // m47: never expose a null descriptor — Parcel.writeInterfaceToken(null) is a
        // LOG_ALWAYS_FATAL_IF inside ART and aborts the whole guest process (see BinderDescriptor).
        override fun getInterfaceDescriptor(): String =
            descriptorOf(target, fallbackDescriptor)

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return target.transact(code, data, reply, flags)
            }
            val targetDesc = runCatching { target.interfaceDescriptor }.getOrNull()
            // Milestone 22: IGmsServiceBroker methods all return void and deliver results via
            // IGmsCallbacks.onPostInitComplete — dispatch asynchronously without stalling :vgms main thread!
            if (VirtualSpaceRuntime.isAsyncGmsBrokerTransaction(targetDesc, code)) {
                val pIn = Parcel.obtain()
                pIn.appendFrom(data, 0, data.dataSize())
                pIn.setDataPosition(0)
                ipcWorker.execute {
                    val pOut = Parcel.obtain()
                    try {
                        target.transact(code, pIn, pOut, flags)
                    } catch (t: Throwable) {
                        VirtualSpaceDebugger.warn("VGMS_HOST", "OffMainBinderWrapper($svcLabel, asyncBroker code=$code) threw: ${t.javaClass.simpleName}: ${t.message}", applicationContext)
                    } finally {
                        runCatching { pIn.recycle() }
                        runCatching { pOut.recycle() }
                    }
                }
                reply?.writeNoException()
                return true
            }
            val pIn = Parcel.obtain()
            pIn.appendFrom(data, 0, data.dataSize())
            pIn.setDataPosition(data.dataPosition())
            val isOneway = (flags and IBinder.FLAG_ONEWAY) != 0
            val pOut = if (!isOneway && reply != null) Parcel.obtain() else null
            val latch = CountDownLatch(1)
            val okRef = AtomicReference(false)
            val callerDone = AtomicBoolean(false)
            val workerDone = AtomicBoolean(false)

            fun recycleOutIfBothDone() {
                if (pOut != null && callerDone.get() && workerDone.get()) {
                    runCatching { pOut.recycle() }
                }
            }

            ipcWorker.execute {
                try {
                    okRef.set(target.transact(code, pIn, pOut, flags))
                } catch (t: Throwable) {
                    VirtualSpaceDebugger.warn("VGMS_HOST", "OffMainBinderWrapper($svcLabel, code=$code) threw: ${t.javaClass.simpleName}: ${t.message}", applicationContext)
                } finally {
                    runCatching { pIn.recycle() }
                    workerDone.set(true)
                    latch.countDown()
                    recycleOutIfBothDone()
                }
            }

            if (isOneway) {
                callerDone.set(true)
                recycleOutIfBothDone()
                return true
            }

            val completed = runCatching { latch.await(4_000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (completed && reply != null && pOut != null) {
                reply.appendFrom(pOut, 0, pOut.dataSize())
                reply.setDataPosition(0)
            } else if (!completed) {
                VirtualSpaceDebugger.warn("VGMS_HOST", "OffMainBinderWrapper($svcLabel, code=$code) timed out off-main (main thread preserved)", applicationContext)
            }
            callerDone.set(true)
            recycleOutIfBothDone()
            return completed && okRef.get()
        }
    }

    /**
     * m44: [GamesConnectStubBinder.onSignInUnprimed] checked at signIn time.
     *
     * Returns true only when m36 already recorded a failed/empty mint for this caller.
     * Delivery is asynchronous — this must not mint tokens on the binder thread.
     * Returns false while priming is still in flight; the stub holds the callback
     * and the worker drains it (real or synthetic) when the mint settles.
     */
    private fun onSignInUnprimedFor(
        callerPkg: String,
        guest: VirtualSpaceRuntime.LoadedGuestApp,
    ): (IBinder) -> Boolean {
        return { callback ->
            if (!gamesConnectPrimingFailed.contains(callerPkg)) {
                false
            } else {
                gamesConnectPrimedPkgs[callerPkg] = System.currentTimeMillis()
                VirtualSpaceDebugger.warn(
                    "VGMS_HOST",
                    "m44: priming already failed for $callerPkg — delivering synthetic onSignIn(SUCCESS), not forwarding to microG",
                    applicationContext,
                )
                deliverGamesConnectSignInAsync(callerPkg, guest.classLoader, callback)
                true
            }
        }
    }

    private fun normalizeClass(pkg: String, raw: String): String = when {
        raw.startsWith('.') -> pkg + raw
        !raw.contains('.') -> "$pkg.$raw"
        else -> raw
    }

    private fun deliverLocalServiceConnected(serviceConn: Any, comp: ComponentName, binder: IBinder) {
        // m38: same surfacing as the client path — failures log with root cause + raw fallback.
        VirtualSpaceRuntime.GuestBindDelivery.deliver(applicationContext, "VGMS_HOST", serviceConn, comp, binder)
    }
}

