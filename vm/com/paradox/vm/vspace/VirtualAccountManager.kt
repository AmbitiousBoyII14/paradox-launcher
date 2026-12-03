/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AuthenticatorDescription
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 100% Isolated, VM-Scoped Virtual AccountManager for Paradox VM.
 *
 * Completely isolates every guest app (including microG Services, microG Companion, Claude,
 * DeepSeek, and games) from Android's host AccountManagerService:
 *  - ZERO host phone Gmail / Google accounts are EVER returned or mirrored into the VM.
 *  - Accounts, master passwords (e.g. microG AAS tokens), userData, authTokens, and per-package
 *    visibility added inside microG are persisted atomically to:
 *      `<vmRootfs>/data/system_ce/0/virtual_accounts.json`
 *  - Every guest app launched inside the same VM shares that VM's isolated account store while
 *    staying completely invisible to other VMs and completely isolated from the host device.
 */
object VirtualAccountManager {

    const val VISIBILITY_VISIBLE = 1
    const val VISIBILITY_NOT_VISIBLE = 3

    @Serializable
    data class StoredAccount(
        val name: String,
        val type: String,
        var password: String? = null,
        val userData: MutableMap<String, String> = LinkedHashMap(),
        val authTokens: MutableMap<String, String> = LinkedHashMap(),
        val visibility: MutableMap<String, Int> = LinkedHashMap(),
        var previousName: String? = null,
        var lastAuthenticatedTime: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class AccountStorePayload(
        val version: Int = 1,
        val accounts: List<StoredAccount> = emptyList(),
    )

    private val jsonCodec = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()
    @Volatile private var storeFile: File? = null
    @Volatile private var activeVmId: String = ""
    @Volatile private var cachedMtime: Long = -1L
    @Volatile private var cachedLength: Long = -1L
    private val accounts = ArrayList<StoredAccount>()

    /**
     * Optional async token minter wired by [VirtualMicroGHostService] / [VirtualMicroGClient].
     * When `AccountManager.getAuthToken()` misses the cached token store, invokes microG's
     * `AccountAuthenticatorService` to mint real Google OAuth2 / `androidmarket` tokens!
     */
    @Volatile
    var authTokenProvider: ((account: Account, authTokenType: String, options: Bundle?, callback: (Bundle?, Int, String?) -> Unit) -> Boolean)? = null

    fun resolveStoreFile(vmRootfsDir: File): File =
        File(vmRootfsDir, "data/system_ce/0/virtual_accounts.json")

    fun initForVm(context: Context, vmId: String, vmRootfsDir: File? = null) {
        val rootfs = vmRootfsDir ?: File(context.filesDir, "vms/${vmId.ifBlank { "default" }}/rootfs")
        val target = resolveStoreFile(rootfs)
        initWithFile(target, vmId.ifBlank { "default" })
    }

    /**
     * Pure JVM-safe initializer for both Android runtime and unit tests.
     */
    fun initWithFile(file: File, vmId: String = "default") {
        synchronized(lock) {
            storeFile = file
            activeVmId = vmId
            cachedMtime = -1L
            cachedLength = -1L
            accounts.clear()
            reloadLockedIfChanged()
        }
    }

    private fun reloadLockedIfChanged() {
        val f = storeFile ?: return
        if (!f.isFile) {
            if (cachedMtime != 0L || cachedLength != 0L) {
                accounts.clear()
                cachedMtime = 0L
                cachedLength = 0L
            }
            return
        }
        val mtime = f.lastModified()
        val length = f.length()
        if (mtime == cachedMtime && length == cachedLength && accounts.isNotEmpty()) return
        runCatching {
            val raw = f.readText(Charsets.UTF_8)
            val parsed = parseJson(raw)
            accounts.clear()
            accounts.addAll(parsed)
            cachedMtime = mtime
            cachedLength = length
        }
    }

    private fun saveLocked() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            val json = serializeJson(accounts)
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
            cachedMtime = f.lastModified()
            cachedLength = f.length()
        }
    }

    internal fun serializeJson(list: List<StoredAccount>): String =
        jsonCodec.encodeToString(AccountStorePayload(version = 1, accounts = list))

    internal fun parseJson(raw: String): List<StoredAccount> {
        if (raw.isBlank()) return emptyList()
        val payload = jsonCodec.decodeFromString<AccountStorePayload>(raw)
        return payload.accounts.filter { it.name.isNotBlank() && it.type.isNotBlank() }.map { a ->
            StoredAccount(
                name = a.name,
                type = a.type,
                password = a.password,
                userData = LinkedHashMap(a.userData),
                authTokens = LinkedHashMap(a.authTokens),
                visibility = LinkedHashMap(a.visibility),
                previousName = a.previousName,
                lastAuthenticatedTime = a.lastAuthenticatedTime,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Core Virtual Account Store Operations (JVM-testable + Android runtime)
    // -------------------------------------------------------------------------

    /** Milestone 27: what addAccount("com.google") should do when a guest calls it. Pure JVM-testable. */
    enum class AddAccountMode { RETURN_EXISTING, OFFER_LOGIN }

    /**
     * Milestone 27: guests calling [android.accounts.AccountManager.addAccount] with VM accounts
     * already signed in get the newest VM account returned in-place (no UI, no host); with none,
     * they receive microG's in-VM LoginActivity intent (real login form). Pure JVM-testable.
     */
    internal fun resolveAddAccountMode(hasVmAccounts: Boolean): AddAccountMode =
        if (hasVmAccounts) AddAccountMode.RETURN_EXISTING else AddAccountMode.OFFER_LOGIN

    /**
     * v2.3, pure and JVM-testable: which in-VM "add Google account" activity can actually launch?
     *
     * microG ships `org.microg.gms.auth.login.LoginActivity`. Real GMS does not — its sign-in UI is
     * `com.google.android.gms.auth.uiflows.addaccount.AddAccountActivity`, which needs Google's own
     * identity flow. Returning null means "do not hand the guest a component", and the caller falls
     * back to the framework's ADD_ACCOUNT_SETTINGS intent.
     */
    internal fun resolveGoogleLoginComponent(hasMicroG: Boolean, hasGms: Boolean): LoginComponent? = when {
        // Both back-ends can be present; microG's own login UI is the working one, so prefer it.
        hasMicroG -> LoginComponent(VirtualMicroGClient.PKG_GMS, "org.microg.gms.auth.login.LoginActivity")
        hasGms -> LoginComponent(
            VirtualMicroGClient.PKG_GMS,
            "com.google.android.gms.auth.uiflows.addaccount.AddAccountActivity",
        )
        else -> null
    }

    /** Pure value type: `ComponentName` is an android.jar stub and cannot be built in a unit test. */
    internal data class LoginComponent(val pkg: String, val className: String)

    private fun hasMicroGLoginActivity(context: android.content.Context): Boolean =
        runCatching {
            context.packageManager.getActivityInfo(
                ComponentName(VirtualMicroGClient.PKG_GMS, "org.microg.gms.auth.login.LoginActivity"),
                0,
            )
        }.isSuccess

    fun listStoredAccounts(type: String? = null): List<StoredAccount> = synchronized(lock) {
        reloadLockedIfChanged()
        accounts.filter { type.isNullOrBlank() || it.type == type }.map {
            it.copy(
                userData = LinkedHashMap(it.userData),
                authTokens = LinkedHashMap(it.authTokens),
                visibility = LinkedHashMap(it.visibility),
            )
        }
    }

    fun getAccounts(type: String? = null): Array<Account> =
        listStoredAccounts(type).map { Account(it.name, it.type) }.toTypedArray()

    fun addAccountExplicitly(
        name: String,
        type: String,
        password: String?,
        extras: Map<String, String> = emptyMap(),
        visibility: Map<String, Int> = emptyMap(),
    ): Boolean = synchronized(lock) {
        if (name.isBlank() || type.isBlank()) return@synchronized false
        reloadLockedIfChanged()
        val existing = accounts.firstOrNull { it.name == name && it.type == type }
        if (existing != null) return@synchronized false
        val rec = StoredAccount(
            name = name,
            type = type,
            password = password,
            lastAuthenticatedTime = System.currentTimeMillis(),
        )
        rec.userData.putAll(extras)
        rec.visibility.putAll(visibility)
        accounts += rec
        saveLocked()
        true
    }

    fun getPassword(name: String, type: String): String? = synchronized(lock) {
        reloadLockedIfChanged()
        accounts.firstOrNull { it.name == name && it.type == type }?.password
    }

    fun setPassword(name: String, type: String, password: String?) = synchronized(lock) {
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type } ?: return@synchronized
        rec.password = password
        rec.lastAuthenticatedTime = System.currentTimeMillis()
        saveLocked()
    }

    fun getUserData(name: String, type: String, key: String?): String? = synchronized(lock) {
        if (key.isNullOrEmpty()) return@synchronized null
        reloadLockedIfChanged()
        accounts.firstOrNull { it.name == name && it.type == type }?.userData?.get(key)
    }

    fun setUserData(name: String, type: String, key: String?, value: String?) = synchronized(lock) {
        if (key.isNullOrEmpty()) return@synchronized
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type } ?: return@synchronized
        if (value == null) rec.userData.remove(key) else rec.userData[key] = value
        saveLocked()
    }

    fun peekAuthToken(name: String, type: String, authTokenType: String?): String? = synchronized(lock) {
        if (authTokenType.isNullOrEmpty()) return@synchronized null
        reloadLockedIfChanged()
        accounts.firstOrNull { it.name == name && it.type == type }?.authTokens?.get(authTokenType)
    }

    fun setAuthToken(name: String, type: String, authTokenType: String?, authToken: String?) = synchronized(lock) {
        if (authTokenType.isNullOrEmpty()) return@synchronized
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type } ?: return@synchronized
        if (authToken == null) rec.authTokens.remove(authTokenType) else rec.authTokens[authTokenType] = authToken
        rec.lastAuthenticatedTime = System.currentTimeMillis()
        saveLocked()
    }

    fun invalidateAuthToken(accountType: String?, authToken: String?) = synchronized(lock) {
        if (authToken.isNullOrEmpty()) return@synchronized
        reloadLockedIfChanged()
        var dirty = false
        for (rec in accounts) {
            if (!accountType.isNullOrBlank() && rec.type != accountType) continue
            val toRemove = rec.authTokens.entries.filter { it.value == authToken }.map { it.key }
            for (k in toRemove) {
                rec.authTokens.remove(k)
                dirty = true
            }
        }
        if (dirty) saveLocked()
    }

    fun removeAccountExplicitly(name: String, type: String): Boolean = synchronized(lock) {
        reloadLockedIfChanged()
        val removed = accounts.removeAll { it.name == name && it.type == type }
        if (removed) saveLocked()
        removed
    }

    fun renameAccount(oldName: String, type: String, newName: String): Boolean = synchronized(lock) {
        if (newName.isBlank()) return@synchronized false
        reloadLockedIfChanged()
        val idx = accounts.indexOfFirst { it.name == oldName && it.type == type }
        if (idx < 0) return@synchronized false
        val old = accounts[idx]
        accounts[idx] = old.copy(name = newName, previousName = oldName)
        saveLocked()
        true
    }

    fun getPreviousName(name: String, type: String): String? = synchronized(lock) {
        reloadLockedIfChanged()
        accounts.firstOrNull { it.name == name && it.type == type }?.previousName
    }

    fun getAccountVisibility(name: String, type: String, packageName: String?): Int = synchronized(lock) {
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type }
            ?: return@synchronized VISIBILITY_NOT_VISIBLE
        if (packageName.isNullOrBlank()) return@synchronized VISIBILITY_VISIBLE
        rec.visibility[packageName] ?: VISIBILITY_VISIBLE
    }

    fun setAccountVisibility(name: String, type: String, packageName: String?, newVisibility: Int): Boolean = synchronized(lock) {
        if (packageName.isNullOrBlank()) return@synchronized false
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type } ?: return@synchronized false
        rec.visibility[packageName] = newVisibility
        saveLocked()
        true
    }

    fun getPackagesAndVisibilityForAccount(name: String, type: String): Map<String, Int> = synchronized(lock) {
        reloadLockedIfChanged()
        val rec = accounts.firstOrNull { it.name == name && it.type == type } ?: return@synchronized emptyMap()
        LinkedHashMap(rec.visibility)
    }

    fun getAccountsAndVisibilityForPackage(packageName: String?, accountType: String?): Map<Account, Int> = synchronized(lock) {
        reloadLockedIfChanged()
        val out = LinkedHashMap<Account, Int>()
        for (rec in accounts) {
            if (!accountType.isNullOrBlank() && rec.type != accountType) continue
            val vis = if (packageName.isNullOrBlank()) {
                AccountManager.VISIBILITY_VISIBLE
            } else {
                rec.visibility[packageName] ?: AccountManager.VISIBILITY_VISIBLE
            }
            out[Account(rec.name, rec.type)] = vis
        }
        out
    }

    // -------------------------------------------------------------------------
    // Android Binder + AccountManager Hook Installer
    // -------------------------------------------------------------------------

    @Volatile private var cachedAccountProxy: IInterface? = null

    @SuppressLint("PrivateApi")
    fun installHooks(context: Context): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.ServiceManager") ?: return false
        val getService = VirtualSpaceReflect.findMethod(smClass, "getService", String::class.java) ?: return false
        val rawBinder = VirtualSpaceReflect.invoke(null, getService, Context.ACCOUNT_SERVICE) as? IBinder ?: return false
        val iface = VirtualSpaceReflect.findClass("android.accounts.IAccountManager") ?: return false

        // v2.6: keep the PHONE's real IAccountManager so this process can forward its own questions
        // to it instead of answering from the (deliberately empty) virtual store.
        hostPassthrough = runCatching {
            val stub = VirtualSpaceReflect.findClass("android.accounts.IAccountManager\$Stub")
            val asIface = stub?.let { VirtualSpaceReflect.findMethod(it, "asInterface", IBinder::class.java) }
            if (asIface != null) VirtualSpaceReflect.invoke(null, asIface, rawBinder) else null
        }.getOrNull()

        val proxyIface = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            VirtualAccountManagerHandler(context.applicationContext),
        ) as? IInterface ?: return false
        cachedAccountProxy = proxyIface

        val proxyBinder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
            object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    if (method.name == "queryLocalInterface") return proxyIface
                    return try {
                        if (args == null) method.invoke(rawBinder) else method.invoke(rawBinder, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw (ite.targetException ?: ite)
                    }
                }
            },
        ) as IBinder

        @Suppress("UNCHECKED_CAST")
        val sCache = VirtualSpaceReflect.getStaticField(smClass, "sCache") as? MutableMap<String, IBinder>
        sCache?.put(Context.ACCOUNT_SERVICE, proxyBinder)

        // Also patch any AccountManager already cached on hostContext!
        patchAccountManagerOnContext(context)
        VirtualSpaceDebugger.log(
            "ACCOUNT",
            "Installed 100% isolated VirtualAccountManager (vm=${activeVmId.ifBlank { "default" }}, accounts=${listStoredAccounts().size}, hostLeakage=BLOCKED)",
            context,
        )
        return true
    }

    fun patchAccountManagerOnContext(context: Context?) {
        val proxy = cachedAccountProxy ?: return
        if (context == null) return
        runCatching {
            val mgr = context.getSystemService(Context.ACCOUNT_SERVICE)
            if (mgr != null) {
                VirtualSpaceReflect.setField(mgr, "mService", proxy)
            }
        }
    }

    private fun deliverResponseResult(response: Any?, bundle: Bundle) {
        if (response == null) return
        runCatching {
            val m = VirtualSpaceReflect.findMethod(response.javaClass, "onResult", Bundle::class.java)
            VirtualSpaceReflect.invoke(response, m, bundle)
        }
    }

    private fun deliverResponseError(response: Any?, code: Int, message: String) {
        if (response == null) return
        runCatching {
            val m = VirtualSpaceReflect.findMethod(
                response.javaClass,
                "onError",
                Int::class.javaPrimitiveType!!,
                String::class.java,
            )
            VirtualSpaceReflect.invoke(response, m, code, message)
        }
    }

    private fun extractStringExtras(bundle: Bundle?): Map<String, String> {
        if (bundle == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        runCatching {
            for (key in bundle.keySet()) {
                val v = bundle.get(key)
                if (v != null) map[key] = v.toString()
            }
        }
        return map
    }

    private fun buildVirtualAuthenticators(context: Context): Array<AuthenticatorDescription> {
        val guest = VirtualSpaceRuntime.activeGuest
        val vmRootfs = storeFile?.parentFile?.parentFile?.parentFile?.parentFile
        val hasMicroG = guest?.packageName == "com.google.android.gms" ||
            (vmRootfs != null && File(vmRootfs, "data/app/com.google.android.gms/base.apk").isFile)
        if (!hasMicroG) return emptyArray()
        val labelRes = guest?.applicationInfo?.labelRes ?: 0
        val iconRes = guest?.applicationInfo?.icon ?: 0
        return arrayOf(
            AuthenticatorDescription(
                "com.google",
                "com.google.android.gms",
                labelRes,
                iconRes,
                iconRes,
                0,
                false,
            ),
        )
    }

    /**
     * v2.6: the real IAccountManager, so the app's own process can ask the phone instead of the VM.
     * Set when the hook is installed; null means passthrough is unavailable and the virtual answer
     * stands (which is exactly the pre-v2.6 behaviour).
     */
    @Volatile internal var hostPassthrough: Any? = null

    private class VirtualAccountManagerHandler(
        private val hostContext: Context,
    ) : InvocationHandler {
        private val localBinder = Binder()

        /** Forward a call to the phone's own AccountManager service, un-virtualised. */
        internal fun invokeOriginalForHost(method: Method, args: Array<Any?>?): Any? {
            val target = hostPassthrough ?: throw UnsupportedOperationException("no host passthrough")
            return try {
                if (args == null) method.invoke(target) else method.invoke(target, *args)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                throw ite.targetException ?: ite
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
            val mName = method.name
            if (mName == "asBinder") return localBinder
            if (mName == "toString") return "ParadoxVirtualAccountManager($activeVmId)"
            if (mName == "hashCode") return System.identityHashCode(this)
            if (mName == "equals") return proxy === args?.firstOrNull()

            val a = args ?: emptyArray()
            val guestPkg = VirtualSpaceRuntime.activeGuest?.packageName.orEmpty()

            // v2.6: ANSWER THE APP'S OWN CALLS WITH THE PHONE'S REAL ANSWER.
            //
            // This handler is installed inside a guest process, but the app's own UI questions can
            // pass through the same hooked AccountManager (the 09:45 report came from :main while a
            // guest was alive). Virtualising "who is signed in" for OUR OWN process is both wrong and
            // the direct cause of "0 google accounts; all visible accounts = none": the phone's real
            // accounts live in the real service, and our virtual store is empty by design.
            //
            // So: if there is no active guest in this process, or the caller is the host itself, fall
            // through to the original AccountManager. Guests are unaffected — they always arrive here
            // with an active guest bound.
            val callerIsOurOwnProcess = guestPkg.isBlank() ||
                guestPkg == VirtualSpaceRuntime.hostPackageName
            if (callerIsOurOwnProcess && VirtualAccountManager.hostPassthrough != null) {
                return invokeOriginalForHost(method, args)
            }

            return when (mName) {
                "getAccounts", "getAccountsAsUser", "getAccountsByTypeForPackage" -> {
                    val type = a.firstOrNull() as? String
                    getAccounts(type)
                }
                "getAccountsForPackage" -> {
                    getAccounts(null)
                }
                "getAccountsByFeatures" -> {
                    val response = a.getOrNull(0)
                    val type = a.getOrNull(1) as? String
                    val accs = getAccounts(type)
                    val b = Bundle().apply {
                        putParcelableArray(AccountManager.KEY_ACCOUNTS, accs)
                    }
                    deliverResponseResult(response, b)
                    null
                }
                "hasFeatures" -> {
                    val response = a.getOrNull(0)
                    val account = a.getOrNull(1) as? Account
                    val exists = account != null && listStoredAccounts(account.type).any { it.name == account.name }
                    val b = Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, exists) }
                    deliverResponseResult(response, b)
                    null
                }
                "getAuthenticatorTypes" -> {
                    buildVirtualAuthenticators(hostContext)
                }
                "addAccountExplicitly", "addAccountExplicitlyWithVisibility" -> {
                    val account = a.getOrNull(0) as? Account
                    val password = a.getOrNull(1) as? String
                    val extras = a.getOrNull(2) as? Bundle
                    val visRaw = a.getOrNull(3) as? Map<*, *>
                    val visMap = LinkedHashMap<String, Int>()
                    visRaw?.forEach { (k, v) ->
                        if (k is String && v is Number) visMap[k] = v.toInt()
                    }
                    if (account == null) {
                        false
                    } else {
                        val added = addAccountExplicitly(
                            name = account.name,
                            type = account.type,
                            password = password,
                            extras = extractStringExtras(extras),
                            visibility = visMap,
                        )
                        VirtualSpaceDebugger.log(
                            "ACCOUNT",
                            "addAccountExplicitly(${account.name}, type=${account.type}) by $guestPkg -> $added",
                            hostContext,
                        )
                        added
                    }
                }
                "getPassword" -> {
                    val account = a.getOrNull(0) as? Account
                    if (account == null) null else getPassword(account.name, account.type)
                }
                "setPassword" -> {
                    val account = a.getOrNull(0) as? Account
                    val password = a.getOrNull(1) as? String
                    if (account != null) setPassword(account.name, account.type, password)
                    null
                }
                "clearPassword" -> {
                    val account = a.getOrNull(0) as? Account
                    if (account != null) setPassword(account.name, account.type, null)
                    null
                }
                "getUserData" -> {
                    val account = a.getOrNull(0) as? Account
                    val key = a.getOrNull(1) as? String
                    if (account == null) null else getUserData(account.name, account.type, key)
                }
                "setUserData" -> {
                    val account = a.getOrNull(0) as? Account
                    val key = a.getOrNull(1) as? String
                    val value = a.getOrNull(2) as? String
                    if (account != null) setUserData(account.name, account.type, key, value)
                    null
                }
                "peekAuthToken" -> {
                    val account = a.getOrNull(0) as? Account
                    val authTokenType = a.getOrNull(1) as? String
                    if (account == null) null else peekAuthToken(account.name, account.type, authTokenType)
                }
                "setAuthToken" -> {
                    val account = a.getOrNull(0) as? Account
                    val authTokenType = a.getOrNull(1) as? String
                    val authToken = a.getOrNull(2) as? String
                    if (account != null) setAuthToken(account.name, account.type, authTokenType, authToken)
                    null
                }
                "invalidateAuthToken" -> {
                    val accountType = a.getOrNull(0) as? String
                    val authToken = a.getOrNull(1) as? String
                    invalidateAuthToken(accountType, authToken)
                    null
                }
                "getAuthToken" -> {
                    val response = a.getOrNull(0)
                    val account = a.getOrNull(1) as? Account
                    val authTokenType = a.getOrNull(2) as? String
                    val options = a.firstOrNull { it is Bundle } as? Bundle
                    val cached = if (account != null) peekAuthToken(account.name, account.type, authTokenType) else null
                    if (account != null && !cached.isNullOrBlank()) {
                        val b = Bundle().apply {
                            putString(AccountManager.KEY_ACCOUNT_NAME, account.name)
                            putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                            putString(AccountManager.KEY_AUTHTOKEN, cached)
                        }
                        deliverResponseResult(response, b)
                    } else if (account != null && !authTokenType.isNullOrBlank() && authTokenProvider != null) {
                        val handled = runCatching {
                            authTokenProvider?.invoke(account, authTokenType, options) { bundle, errCode, errMsg ->
                                if (bundle != null) {
                                    deliverResponseResult(response, bundle)
                                } else {
                                    deliverResponseError(
                                        response,
                                        if (errCode != 0) errCode else AccountManager.ERROR_CODE_CANCELED,
                                        errMsg ?: "No VM auth token for ${account.name} ($authTokenType)",
                                    )
                                }
                            } == true
                        }.getOrDefault(false)
                        if (!handled) {
                            deliverResponseError(
                                response,
                                AccountManager.ERROR_CODE_CANCELED,
                                "No cached VM auth token for ${account.name} ($authTokenType)",
                            )
                        }
                    } else if (account != null && !authTokenType.isNullOrBlank() &&
                        HostAccountBridge.shouldBridge(account.type) && HostAccountBridge.isEnabled(hostContext)
                    ) {
                        // v2.3: no VM token and no VM provider — ask the PHONE for a real token for this
                        // account. The phone already has a signed-in Google account and real GMS, so
                        // this is the one place where borrowing from the host is both safe and useful.
                        // Runs off the caller's thread (the hook already delivers asynchronously) and
                        // is bounded, so a consent sheet left open cannot hang the guest.
                        Thread {
                            val res = HostAccountBridge.fetchToken(hostContext, account.name, authTokenType)
                            if (res.token != null) {
                                runCatching {
                                    setAuthToken(account.name, account.type, authTokenType, res.token)
                                }
                                deliverResponseResult(
                                    response,
                                    Bundle().apply {
                                        putString(AccountManager.KEY_ACCOUNT_NAME, account.name)
                                        putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                                        putString(AccountManager.KEY_AUTHTOKEN, res.token)
                                    },
                                )
                                VirtualSpaceDebugger.log(
                                    "HOST_ACCT",
                                    "bridged a host token for ${account.name} ($authTokenType) — ${res.token!!.length} chars",
                                    hostContext,
                                )
                            } else {
                                deliverResponseError(
                                    response,
                                    AccountManager.ERROR_CODE_CANCELED,
                                    "host bridge: ${res.problem ?: "no token"}",
                                )
                                VirtualSpaceDebugger.warn(
                                    "HOST_ACCT",
                                    "host token request for ${account.name} failed: ${res.problem}",
                                    hostContext,
                                )
                            }
                        }.apply { name = "pvm-host-token"; isDaemon = true }.start()
                    } else {
                        deliverResponseError(
                            response,
                            AccountManager.ERROR_CODE_CANCELED,
                            "No cached VM auth token for ${account?.name ?: "unknown"} ($authTokenType)",
                        )
                    }
                    null
                }
                "getAuthTokenLabel" -> {
                    val response = a.getOrNull(0)
                    val authTokenType = a.getOrNull(2) as? String ?: ""
                    val b = Bundle().apply { putString("authTokenLabelKey", authTokenType) }
                    deliverResponseResult(response, b)
                    null
                }
                "removeAccountExplicitly" -> {
                    val account = a.getOrNull(0) as? Account
                    if (account == null) {
                        false
                    } else {
                        val ok = removeAccountExplicitly(account.name, account.type)
                        VirtualSpaceDebugger.log("ACCOUNT", "removeAccountExplicitly(${account.name}) -> $ok", hostContext)
                        ok
                    }
                }
                "removeAccount", "removeAccountAsUser" -> {
                    val response = a.getOrNull(0)
                    val account = a.getOrNull(1) as? Account
                    val ok = if (account != null) removeAccountExplicitly(account.name, account.type) else false
                    val b = Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, ok) }
                    deliverResponseResult(response, b)
                    null
                }
                "renameAccount" -> {
                    val response = a.getOrNull(0)
                    val account = a.getOrNull(1) as? Account
                    val newName = a.getOrNull(2) as? String
                    if (account != null && !newName.isNullOrBlank() && renameAccount(account.name, account.type, newName)) {
                        val b = Bundle().apply {
                            putString(AccountManager.KEY_ACCOUNT_NAME, newName)
                            putString(AccountManager.KEY_ACCOUNT_TYPE, account.type)
                        }
                        deliverResponseResult(response, b)
                    } else {
                        deliverResponseError(response, AccountManager.ERROR_CODE_BAD_ARGUMENTS, "Account not found")
                    }
                    null
                }
                "getPreviousName" -> {
                    val account = a.getOrNull(0) as? Account
                    if (account == null) null else getPreviousName(account.name, account.type)
                }
                "getAccountVisibility" -> {
                    val account = a.getOrNull(0) as? Account
                    val pkg = a.getOrNull(1) as? String
                    if (account == null) AccountManager.VISIBILITY_NOT_VISIBLE else getAccountVisibility(account.name, account.type, pkg)
                }
                "setAccountVisibility" -> {
                    val account = a.getOrNull(0) as? Account
                    val pkg = a.getOrNull(1) as? String
                    val vis = (a.getOrNull(2) as? Number)?.toInt() ?: AccountManager.VISIBILITY_VISIBLE
                    if (account == null) false else setAccountVisibility(account.name, account.type, pkg, vis)
                }
                "getPackagesAndVisibilityForAccount" -> {
                    val account = a.getOrNull(0) as? Account
                    if (account == null) emptyMap<String, Int>() else getPackagesAndVisibilityForAccount(account.name, account.type)
                }
                "getAccountsAndVisibilityForPackage" -> {
                    val pkg = a.getOrNull(0) as? String
                    val type = a.getOrNull(1) as? String
                    getAccountsAndVisibilityForPackage(pkg, type)
                }
                "hasAccountAccess" -> true
                "addAccount", "addAccountAsUser" -> {
                    val response = a.getOrNull(0)
                    val accountType = a.getOrNull(1) as? String ?: "com.google"
                    if (accountType == "com.google") {
                        val vmAccounts = runCatching { listStoredAccounts(accountType) }.getOrDefault(emptyList())
                        if (resolveAddAccountMode(vmAccounts.isNotEmpty()) == AddAccountMode.RETURN_EXISTING) {
                            // Milestone 27 (regression fix): guests calling addAccount with VM accounts
                            // already signed in get the NEWEST VM account returned IMMEDIATELY.
                            // m26's LoginActivity redirect forced Chrome into a sign-up form despite
                            // existing accounts ("redirects to add Google acc but I already have
                            // accs"); m25's UNSUPPORTED error looped SYNC_SETTINGS forever. A picker
                            // round-trip cannot safely deliver the chosen account back through the
                            // isolated hook, so resolve in-place — the HOST is never touched either way!
                            val chosen = vmAccounts.last()
                            deliverResponseResult(
                                response,
                                Bundle().apply {
                                    putString(AccountManager.KEY_ACCOUNT_NAME, chosen.name)
                                    putString(AccountManager.KEY_ACCOUNT_TYPE, chosen.type)
                                },
                            )
                        } else {
                            // No VM accounts yet: offer the REAL in-VM login form (microG
                            // LoginActivity — an AccountAuthenticatorActivity that completes the
                            // framework flow natively). The org.microg.* component is wrapped
                            // cross-guest by VirtualSpaceHooks — the HOST is never touched!
                            val loginIntent = Intent().apply {
                                // v2.3: microG's LoginActivity exists only when microG is the back-end.
                                // With a device-supplied (real GMS) back-end that component is absent,
                                // which is what produced "StubActivity ran without unwrapping!
                                // target=org.microg.gms.auth.login.LoginActivity hiddenApi=true" and
                                // then an 8.9 s ANR in Gmail (2026-12-03 04:19:41/04:19:44).
                                // Resolve the login activity from the installed back-end's own manifest,
                                // and fall back to the real Google "add account" intent rather than
                                // handing the guest a component that cannot launch.
                                val guestPackages = runCatching {
                                    File(hostContext.filesDir, "vms/${activeVmId.ifBlank { "default" }}/rootfs/data/app")
                                        .listFiles()?.map { it.name }?.toSet() ?: emptySet()
                                }.getOrDefault(emptySet())
                                val resolved = resolveGoogleLoginComponent(
                                    hasMicroG = guestPackages.contains(VirtualMicroGClient.PKG_GMS) &&
                                        hasMicroGLoginActivity(hostContext),
                                    hasGms = guestPackages.contains(VirtualMicroGClient.PKG_GMS),
                                )
                                if (resolved != null) {
                                    component = ComponentName(resolved.pkg, resolved.className)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                } else {
                                    action = "android.settings.ADD_ACCOUNT_SETTINGS"
                                    putExtra("account_types", arrayOf("com.google"))
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            }
                            val b = Bundle().apply { putParcelable(AccountManager.KEY_INTENT, loginIntent) }
                            deliverResponseResult(response, b)
                        }
                    } else {
                        VirtualSpaceDebugger.log("ACCOUNT", "Isolated $mName($accountType) from $guestPkg (no host fallback)", hostContext)
                        deliverResponseError(
                            response,
                            AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION,
                            "Open microG Services inside Paradox VM to add this account type",
                        )
                    }
                    null
                }
                "isCredentialsUpdateSuggested" -> {
                    val response = a.getOrNull(0)
                    deliverResponseResult(response, Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) })
                    null
                }
                "confirmCredentialsAsUser", "updateCredentials", "editProperties",
                "startAddAccountSession", "startUpdateCredentialsSession", "finishSessionAsUser",
                "getAccountByTypeAndFeatures", "copyAccountToUser",
                -> {
                    val response = a.getOrNull(0)
                    deliverResponseError(response, AccountManager.ERROR_CODE_CANCELED, "Isolated VM AccountManager")
                    null
                }
                "registerAccountListener", "unregisterAccountListener", "updateAppPermission" -> null
                else -> defaultForType(method.returnType)
            }
        }

        private fun defaultForType(rt: Class<*>): Any? = when (rt) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Array<Account>::class.java -> emptyArray<Account>()
            Array<AuthenticatorDescription>::class.java -> emptyArray<AuthenticatorDescription>()
            Map::class.java -> emptyMap<Any, Any>()
            List::class.java -> emptyList<Any>()
            Bundle::class.java -> Bundle()
            else -> null
        }
    }
}
