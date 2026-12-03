package com.paradox.vm.vspace

import android.accounts.Account
import android.app.Service
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.util.UUID

/**
 * Milestone 34: Ground truth from microG v0.3.18 sources:
 *
 *  - `org.microg.gms.games.GamesConnectService.signIn` answers via
 *    `IGamesConnectCallbacks.onSignIn(Status, GamesSignInResponse)`, but only after
 *    `AuthManager.isPermitted` (per-app consent) AND its lifecycle reaches STARTED
 *    (`launchWhenStarted` — never fired inside the hosted-service engine!).
 *  - `isPermitted` reads AccountManager userdata key `"perm." + packageName + ":" +
 *    packageSignatureDigest + ":" + service` — the combined-scopes key our mint wrote never
 *    matched microG's `oauth2:...games_lite`-only check, so consent was effectively absent.
 *  - `GamesSignInResponse` is an AutoSafeParcelable with a single `@Field(1) gameRunToken`.
 */
object VgmsServiceStubPolicy {
    const val GAMES_CONNECT_ACTION = "com.google.android.gms.games.internal.connect.service.START"
    const val APPSHORTCUTS_ACTION = "com.google.android.gms.games.internal.appshortcuts.service.START"
    const val LICENSING_BG_ACTION = "com.android.vending.licensing.IBackgroundLicensingService"
    const val LICENSING_ACTION = "com.android.vending.licensing.ILicensingService"
    const val DEKU_BROKER_ACTION = "com.google.android.play.deku.action.BIND_DEKU_BROKER_SERVICE"

    /**
     * m45: Play Store's anti-tamper key-transfer service. PairIP guests bind it through the
     * `com.android.vending` package (observed: Zombie Catchers
     * `com.android.vending.securedatatransfer.IAntiTamperKeyTransferService`). Neither microG
     * Companion nor any VM stub implements it, so the bind returns a null binder and the guest's
     * licensing startup can wait on it forever.
     */
    const val ANTITAMPER_KEY_TRANSFER_ACTION =
        "com.android.vending.securedatatransfer.IAntiTamperKeyTransferService"

    /**
     * m45: how a guest-visible null licensing/anti-tamper binder should be described.
     * Pure JVM-testable so the wording of the most confusing failure mode is pinned by a test.
     */
    fun describeNullBind(targetPkg: String, action: String?): String {
        val isLicensing = action == LICENSING_ACTION || action == LICENSING_BG_ACTION
        val isAntiTamper = action == ANTITAMPER_KEY_TRANSFER_ACTION
        return when {
            isAntiTamper || isLicensing ->
                "LICENSE BIND FAILED: $targetPkg does not provide '${action.orEmpty()}'. " +
                    "The VM does not synthesise a LICENSED result for this service, so a guest that " +
                    "blocks its splash screen on it will stay on the loading screen. Fix by installing " +
                    "microG Companion in this VM, or by using a build that does not require the " +
                    "Play anti-tamper key transfer."
            else ->
                "SERVICE BIND FAILED: $targetPkg does not provide '${action.orEmpty()}'."
        }
    }

    /** microG GamesSignInActivity result contract (extensions.kt — exact strings). */
    const val GAMES_EXTRA_ACCOUNT = "com.google.android.gms.games.ACCOUNT"

    /** microG AuthSignInActivity result contract (AuthConstants — exact strings). */
    const val AUTH_SIGN_IN_STATUS_EXTRA = "googleSignInStatus"
    const val AUTH_SIGN_IN_ACCOUNT_EXTRA = "googleSignInAccount"

    /** The exact service strings microG's games consent check uses (GamesConnectService.kt). */
    val GAME_CONSENT_SERVICES = listOf(
        "oauth2:https://www.googleapis.com/auth/games_lite",
        "oauth2:https://www.googleapis.com/auth/games",
    )

    enum class StubKind { GAMES_CONNECT, LICENSING, APPSHORTCUTS, DEKU_BROKER, NONE }

    /** Pure JVM-testable: which :vgms bind action must be answered by a VM stub binder. */
    fun classify(action: String?): StubKind = when (action) {
        GAMES_CONNECT_ACTION -> StubKind.GAMES_CONNECT
        LICENSING_BG_ACTION, LICENSING_ACTION -> StubKind.LICENSING
        APPSHORTCUTS_ACTION -> StubKind.APPSHORTCUTS
        DEKU_BROKER_ACTION -> StubKind.DEKU_BROKER
        else -> StubKind.NONE
    }

    /** Pure JVM-testable: m34 spec — a mint without a real ID token is FAILED, never OK-cached. */
    fun isPrimedAcceptable(success: Boolean, idTokenLen: Int): Boolean = success && idTokenLen > 0

    /** Pure JVM-testable: bound the priming retry loop (max attempts per guest package). */
    fun attemptsExhausted(attempt: Int, max: Int = 5): Boolean = attempt >= max

    /** Pure JVM-testable: primed-token freshness for the GamesConnect stub (30 min TTL). */
    fun isPrimedFresh(recordedAtMs: Long, nowMs: Long, ttlMs: Long = 30L * 60_000L): Boolean =
        recordedAtMs > 0 && nowMs >= recordedAtMs && (nowMs - recordedAtMs) <= ttlMs
}

/**
 * Milestone 35: Stub for `com.google.android.gms.games.internal.connect.service.START`.
 *
 * Transaction 1 = `signIn(IGamesConnectCallbacks callback, in GamesSignInRequest request)`.
 *
 * m35 protocol fix (real-Play semantics, from the 15:54 logs):
 *  - The SDK's signIn call must RETURN before the callback arrives — real GMS completes the
 *    sign-in ASYNCHRONOUSLY. m34 delivered the callback INLINE inside the transaction (microG
 *    proxy = blocking transact back into the game while its own binder call is in flight) —
 *    a textbook nested-binder deadlock: SDK's signIn never gets its reply, its callback queue
 *    never drains, the game freezes at the logo and PairIP's watchdog SIGKILLs at ~50s.
 *  - Now: capture the callback binder, reply IMMEDIATELY (void), and deliver
 *    `onSignIn(Status.SUCCESS, GamesSignInResponse(gameRunToken))` from a dedicated delivery
 *    thread with FLAG_ONEWAY marshalling — byte-identical to what real Play sends, no deadlock.
 *  - When NOT primed: capture the callback (pending map), forward the ORIGINAL parcel untouched
 *    to microG (position restored) whose SIGN_IN_REQUIRED+resolution drives consent+priming,
 *    and the host DRAINS the pending callback once the mint completes.
 */
/**
 * m47: Hides a wrapper binder whose `getInterfaceDescriptor()` would be null.
 *
 * Any `Binder` returned to a guest must answer `getInterfaceDescriptor()` with a non-null String:
 * AIDL stub code calls `Parcel.writeInterfaceToken(descriptor)` before every transaction, and the
 * platform implementation is `LOG_ALWAYS_FATAL_IF(str == nullptr)` — i.e. a null descriptor is an
 * instant SIGABRT of the whole guest process, with a tombstone that points at the guest's AIDL
 * call and gives no hint about the VM. Wrappers created via `attachInterface(null, ...)` are the
 * usual offenders, so [descriptorOf] is used at every point where a binder crosses into a guest.
 */
internal object BinderDescriptor {

    /** Pure JVM-testable: the best non-null descriptor for [binder], or [fallback]. */
    internal fun resolve(readDescriptor: () -> String?, fallback: String): String {
        val raw = runCatching(readDescriptor).getOrNull()
        return raw?.takeIf { it.isNotBlank() } ?: fallback
    }
}

/**
 * m47: reads a binder's interface descriptor without ever returning null.
 * [fallback] must be the AIDL descriptor of the service the client believes it is talking to.
 */
internal fun descriptorOf(binder: IBinder, fallback: String): String =
    BinderDescriptor.resolve({ binder.interfaceDescriptor }, fallback)

/**
 * m48: Last line of defence for the m47 abort.
 *
 * m47 fixed the one stub we knew about, and the very next device run still aborted with
 * `Assertion failed: str == nullptr` inside `Parcel.writeInterfaceToken`, ~8 s after
 * `onServiceConnected(GamesConnectService)` was delivered while the caller sat on its
 * `GoogleApiHandler` thread (2026-12-03 02:44:25). So the null descriptor was coming from a binder
 * we had NOT audited — a raw `Binder` handed straight through `writeStrongBinder`, not one of the
 * `attachInterface` stubs.
 *
 * Rather than keep guessing, every binder that crosses into a guest now goes through
 * [Guard]ed: it keeps the real binder's transaction behaviour but always answers
 * `getInterfaceDescriptor()` with something usable, and it records the wrapper in-process so the
 * very next crash report carries a breadcrumb naming it. That converts a silent ART abort with a
 * guest-only tombstone into a named VM bug.
 */
internal object BinderGuard {

    /** Descriptor used only when the wrapped binder refuses to answer at all. */
    const val UNKNOWN_DESCRIPTOR = "paradox.unknown.IBinder"

    /** Pure JVM-testable: the descriptor a guest must see, never null and never blank. */
    internal fun safeDescriptor(raw: String?, fallback: String): String =
        raw?.takeIf { it.isNotBlank() } ?: fallback.takeIf { it.isNotBlank() } ?: UNKNOWN_DESCRIPTOR

    /** m48: wrapper instances handed to guests, newest last (breadcrumb for crash reports). */
    private val handed: java.util.concurrent.CopyOnWriteArrayList<String> =
        java.util.concurrent.CopyOnWriteArrayList()

    internal fun recordHandoff(description: String) {
        handed.add(description)
        while (handed.size > 16) handed.removeAt(0)
    }

    internal fun recentHandoffs(): List<String> = handed.toList()

    /**
     * Wraps [target] so a guest can never observe a null descriptor. `queryLocalInterface` is
     * forced to null so clients always transact across the (local) binder rather than invoking the
     * interface in-process — the same rule the m38 stubs follow for AIDL correctness.
     */
    internal fun guard(target: IBinder, label: String): IBinder {
        val desc = safeDescriptor(runCatching { target.interfaceDescriptor }.getOrNull(), "")
        recordHandoff("$label descriptor=$desc")
        return GuardedBinder(target, label, desc)
    }

    private class GuardedBinder(
        private val target: IBinder,
        private val label: String,
        private val descriptor: String,
    ) : Binder() {

        override fun getInterfaceDescriptor(): String =
            safeDescriptor(runCatching { target.interfaceDescriptor }.getOrNull(), descriptor)

        override fun queryLocalInterface(descriptor: String): IInterface? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(getInterfaceDescriptor())
                return true
            }
            return runCatching { target.transact(code, data, reply, flags) }.getOrElse { false }
        }

        override fun isBinderAlive(): Boolean = runCatching { target.isBinderAlive }.getOrDefault(false)

        override fun pingBinder(): Boolean = runCatching { target.pingBinder() }.getOrDefault(false)

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            runCatching { target.linkToDeath(recipient, flags) }
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            runCatching { target.unlinkToDeath(recipient, flags) }.getOrDefault(false)
    }
}

class GamesConnectStubBinder(
    private val callerPkg: String,
    private val microGClassLoader: ClassLoader,
    private val microGBinder: IBinder,
    private val isPrimed: () -> Boolean,
    /**
     * m39: Called when signIn (code=1) arrives unprimed and microG priming already failed
     * (m36 returned idTokenLen=0 accessTokenLen=0). Returns true if the host was able to
     * deliver SUCCESS immediately from cached/minted tokens, false if microG forward is
     * still required.
     */
    private val onSignInUnprimed: ((callback: IBinder) -> Boolean)? = null,
) : Binder() {

    /**
     * m38: expose the interface descriptor exactly like the real microG binder does
     *  (null local-interface owner — Binder is not an IInterface; clients always remote).
     *
     * m47: the descriptor ALSO has to be readable through `getInterfaceDescriptor()`, and this
     * binder has to override it explicitly. `attachInterface(IInterface?, String)` only sets the
     * descriptor when the first argument is non-null; with `null` the inherited
     * `Binder.getInterfaceDescriptor()` returns null, and the very next
     * `Parcel.writeInterfaceToken(null)` aborts the whole process inside ART:
     *
     *     Abort message: 'Assertion failed: str == nullptr'
     *     android::android_os_Parcel_writeInterfaceToken
     *     ...zabk.onConnected -> zacn.doExecute -> vp2.accept -> Pi1.A1
     *
     * That is what killed Zombie Catchers ~6 s into every run (2026-12-03 02:02 and 02:05) on a
     * thread literally named `GoogleApiHandler`. Keep the null local interface (so
     * queryLocalInterface keeps returning null and AIDL clients always transact) but answer the
     * descriptor question.
     */
    init {
        attachInterface(null, GAMES_CONNECT_DESCRIPTOR)
    }

    override fun getInterfaceDescriptor(): String = GAMES_CONNECT_DESCRIPTOR

    /** m38: once-per-code markers so handshake transactions (code != 1) become visible. */
    private val loggedTxnCodes = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == 1) {
            val primed = runCatching { isPrimed() }.getOrDefault(false)
            var captured: IBinder? = null
            runCatching {
                data.enforceInterface(GAMES_CONNECT_DESCRIPTOR)
                captured = data.readStrongBinder()
            }
            // Restore the parcel so the microG forward (if any) stays byte-identical.
            data.setDataPosition(0)
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m35: GamesConnect signIn txn from $callerPkg (primed=$primed, callback=${captured != null})",
                null,
            )
            if (primed) {
                // Reply FIRST (void), deliver the callback asynchronously — never inline.
                reply?.writeNoException()
                captured?.let { deliverGamesConnectSignInAsync(callerPkg, microGClassLoader, it) }
                    ?: VirtualSpaceDebugger.warn(
                        "VGMS_HOST",
                        "m35: GamesConnect signIn from $callerPkg primed but callback binder missing",
                        null,
                    )
                return true
            }
            // m39/m44: do not forward signIn to microG while unprimed.
            // Forwarding is SIGN_IN_REQUIRED → ConsentSignInActivity instant-OK → microG retry
            // until PairIP SIGKILL, or a null-descriptor binder → ART abort in writeInterfaceToken.
            // Hold the callback (reply void now). Host drains it when priming finishes —
            // real token or synthetic onSignIn(SUCCESS). If the host already knows priming
            // failed, the lambda delivers immediately and returns true.
            val unprimedHandler = onSignInUnprimed
            if (captured != null && unprimedHandler != null) {
                val callbackBinder = captured
                val deliveredByHost = if (callbackBinder != null) {
                    runCatching { unprimedHandler.invoke(callbackBinder) }.getOrDefault(false)
                } else {
                    false
                }
                if (deliveredByHost) {
                    reply?.writeNoException()
                    VirtualSpaceDebugger.log(
                        "VGMS_HOST",
                        "m39: GamesConnect signIn unprimed-but-delivered for $callerPkg (host synthetic path, skipped microG loop)",
                        null,
                    )
                    return true
                }
            }
            // Still priming (or no handler): ack the transaction and keep the callback.
            // Re-check primed after store so a mint that finished mid-call still delivers once.
            reply?.writeNoException()
            captured?.let { storePendingGamesConnectCallback(callerPkg, it, microGClassLoader) }
                ?: VirtualSpaceDebugger.warn(
                    "VGMS_HOST",
                    "m44: GamesConnect signIn from $callerPkg unprimed and callback binder missing",
                    null,
                )
            if (runCatching { isPrimed() }.getOrDefault(false)) {
                drainPendingGamesConnectCallback(callerPkg)
            }
            return true
        }
        if (loggedTxnCodes.add(code)) {
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m38: GamesConnect txn code=$code from $callerPkg (forwarding to microG)",
                null,
            )
        }
        return try {
            microGBinder.transact(code, data, reply, flags)
        } catch (t: Throwable) {
            super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        const val GAMES_CONNECT_DESCRIPTOR = "com.google.android.gms.games.internal.connect.IGamesConnectService"
        const val CALLBACK_DESCRIPTOR = "com.google.android.gms.games.internal.connect.IGamesConnectCallbacks"
    }
}

/** m35: pending GamesConnect callbacks captured on the unprimed forward (per caller package). */
internal class PendingGamesConnectCallback(
    val binder: IBinder,
    val classLoader: ClassLoader,
    val recordedAtMs: Long,
)

private val pendingGamesConnectCallbacks =
    java.util.concurrent.ConcurrentHashMap<String, PendingGamesConnectCallback>()

private val gamesConnectDeliveryPool = java.util.concurrent.Executors.newCachedThreadPool { r ->
    Thread(r, "vgms-games-connect-delivery").apply { isDaemon = true }
}

/** m35: remember the SDK's callback so the host can complete sign-in AFTER priming (async). */
internal fun storePendingGamesConnectCallback(pkg: String, binder: IBinder, classLoader: ClassLoader) {
    pendingGamesConnectCallbacks[pkg] = PendingGamesConnectCallback(binder, classLoader, System.currentTimeMillis())
    VirtualSpaceDebugger.log(
        "VGMS_HOST",
        "m35: GamesConnect callback captured for $pkg (will deliver async onSignIn once primed)",
        null,
    )
}

/**
 * m35: complete a captured sign-in — called when the caller's token mint completes
 * (host side) and when a GamesConnect bind is served for an already-primed caller.
 */
internal fun drainPendingGamesConnectCallback(pkg: String, nowMs: Long = System.currentTimeMillis()) {
    val pending = pendingGamesConnectCallbacks.remove(pkg) ?: return
    // The captured binder belongs to a possibly-died game process — bounded freshness.
    if (!VgmsServiceStubPolicy.isPrimedFresh(pending.recordedAtMs, nowMs, ttlMs = 10L * 60_000L)) {
        VirtualSpaceDebugger.log(
            "VGMS_HOST",
            "m35: pending GamesConnect callback for $pkg expired (${pending.recordedAtMs}) — dropped",
            null,
        )
        return
    }
    deliverGamesConnectSignInAsync(pkg, pending.classLoader, pending.binder, drained = true)
}

/** m35: deliver on a dedicated thread — NEVER inside an in-flight transaction. */
internal fun deliverGamesConnectSignInAsync(
    callerPkg: String,
    microGClassLoader: ClassLoader,
    callback: IBinder,
    drained: Boolean = false,
) {
    gamesConnectDeliveryPool.execute {
        val ok = deliverGamesConnectSignIn(callerPkg, microGClassLoader, callback)
        if (drained && ok) {
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m35: pending GamesConnect callback drained for $callerPkg",
                null,
            )
        }
    }
}

/**
 * Milestone 35: Delivers `IGamesConnectCallbacks.onSignIn(Status.SUCCESS,
 * GamesSignInResponse(gameRunToken))` to the GAME's callback binder.
 *
 * Hand-marshalled with the CLASSIC AIDL in-param layout (interface token, null-marker int +
 * writeToParcel per argument — the exact bytes microG's own generated proxy writes) and
 * FLAG_ONEWAY: the callback must never block the delivery thread (the game's callback stub
 * may hop threads internally).
 */
internal fun deliverGamesConnectSignIn(callerPkg: String, microGClassLoader: ClassLoader, callback: IBinder): Boolean {
    val prevCl = Thread.currentThread().contextClassLoader
    Thread.currentThread().contextClassLoader = microGClassLoader
    return try {
        val callbackDescriptor = GamesConnectStubBinder.CALLBACK_DESCRIPTOR
        val statusCls = microGClassLoader.loadClass("com.google.android.gms.common.api.Status")
        val status = runCatching {
            statusCls.getDeclaredField("SUCCESS").get(null)
        }.getOrElse {
            // Fallback: Status(int) with CommonStatusCodes.SUCCESS == 0
            statusCls.getConstructor(Int::class.javaPrimitiveType!!).newInstance(0)
        } as android.os.Parcelable

        val respCls = microGClassLoader.loadClass("com.google.android.gms.games.internal.connect.GamesSignInResponse")
        val response = respCls.getDeclaredConstructor().newInstance() as android.os.Parcelable
        respCls.getField("gameRunToken").set(response, UUID.randomUUID().toString())

        val delivered = runCatching {
            val p = Parcel.obtain()
            try {
                p.writeInterfaceToken(callbackDescriptor)
                p.writeInt(1) // AIDL in-param null marker: status != null
                status.writeToParcel(p, 0)
                p.writeInt(1) // AIDL in-param null marker: response != null
                response.writeToParcel(p, 0)
                callback.transact(1, p, null, IBinder.FLAG_ONEWAY)
            } finally {
                p.recycle()
            }
            true
        }.getOrDefault(false)

        if (delivered) {
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m34: GamesConnect player delivered to $callerPkg",
                null,
            )
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "m34: GamesConnect onConnected delivered to $callerPkg (onSignIn SUCCESS, gameRunToken minted, async one-way)",
                null,
            )
        } else {
            VirtualSpaceDebugger.warn(
                "VGMS_HOST",
                "m35: GamesConnect onSignIn delivery transact failed for $callerPkg (callback binder dead or protocol mismatch)",
                null,
            )
        }
        delivered
    } catch (t: Throwable) {
        val root = VirtualSpaceDebugger.rootCause(t)
        VirtualSpaceDebugger.warn(
            "VGMS_HOST",
            "m35: GamesConnect onSignIn delivery failed for $callerPkg: ${root.javaClass.simpleName}: ${root.message}",
            null,
        )
        false
    } finally {
        Thread.currentThread().contextClassLoader = prevCl
    }
}

/** Marker the unit tests pin down (must start with m34). */
const val M34_CONSENT_MARKER_PREFIX = "m34: microG consent marked for "

/**
 * Milestone 34: Completes consent INSIDE microG's own storage — drives microG's real
 * `AuthManager.setPermitted(true)` for the exact service keys its games check uses
 * (`oauth2:...games_lite` / `oauth2:...games`). microG itself composes the userdata key
 * (`perm.<pkg>:<signatureDigest>:<service>`) and writes it through the VM's isolated
 * AccountManager — the HOST is never touched. Also registers the Play Games default
 * account via microG's `GamesConfigurationService.setDefaultAccount` so its own
 * `autoSelectLogin` can succeed as backup.
 */
internal fun markMicroGConsentAndDefaultAccount(
    gmsGuest: VirtualSpaceRuntime.LoadedGuestApp,
    account: Account,
    callerPkg: String,
): Boolean {
    val prevCl = Thread.currentThread().contextClassLoader
    Thread.currentThread().contextClassLoader = gmsGuest.classLoader
    return try {
        val gmsCtx: Context = gmsGuest.application ?: return false
        val authMgrCls = gmsGuest.classLoader.loadClass("org.microg.gms.auth.AuthManager")
        val ctor = authMgrCls.getConstructor(
            Context::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        )
        val setPermitted = VirtualSpaceReflect.findMethod(authMgrCls, "setPermitted", Boolean::class.javaPrimitiveType!!)
        var anyMarked = false
        for (service in VgmsServiceStubPolicy.GAME_CONSENT_SERVICES) {
            runCatching {
                val am = ctor.newInstance(gmsCtx, account.name, callerPkg, service)
                VirtualSpaceReflect.findMethod(authMgrCls, "setAccountType", String::class.java)?.invoke(am, account.type)
                setPermitted?.invoke(am, true)
                anyMarked = true
            }
        }
        // Register the Play Games default account (best-effort; signature varies across microG builds)
        runCatching {
            val cfgCls = gmsGuest.classLoader.loadClass("org.microg.gms.games.GamesConfigurationService")
            for (m in cfgCls.declaredMethods.filter { it.name == "setDefaultAccount" }) {
                runCatching {
                    val ps = m.parameterTypes
                    when {
                        ps.size == 3 && ps[0] == Context::class.java && ps[1] == String::class.java && ps[2] == Account::class.java ->
                            m.invoke(null, gmsCtx, callerPkg, account)
                        ps.size == 3 && ps[0] == Context::class.java && ps[1] == String::class.java && ps[2] == String::class.java ->
                            m.invoke(null, gmsCtx, callerPkg, account.name)
                        else -> null
                    } ?: return@runCatching
                }
            }
        }
        if (anyMarked) {
            VirtualSpaceDebugger.log(
                "VGMS_HOST",
                "$M34_CONSENT_MARKER_PREFIX$callerPkg account=${account.name} services=games_lite+games (microG AuthManager.setPermitted)",
                null,
            )
        }
        anyMarked
    } catch (t: Throwable) {
        val root = VirtualSpaceDebugger.rootCause(t)
        VirtualSpaceDebugger.warn(
            "VGMS_HOST",
            "m34: microG consent marking failed for $callerPkg: ${root.javaClass.simpleName}: ${root.message}",
            null,
        )
        false
    } finally {
        Thread.currentThread().contextClassLoader = prevCl
    }
}

/**
 * Milestone 34: microG's GamesConnectService runs its sign-in inside
 * `lifecycleScope.launchWhenStarted` — inside our hosted-service engine the lifecycle never
 * reached STARTED, so the coroutine (and its callback!) never ran. Drive the microG
 * service's androidx lifecycle to STARTED (best-effort reflection) right after creation.
 */
internal fun startMicroGServiceLifecycle(service: Service) {
    runCatching {
        val lifecycle = service.javaClass.getMethod("getLifecycle").invoke(service) ?: return
        val state = lifecycle.javaClass.getMethod("getCurrentState").invoke(lifecycle)
        val stateName = state.javaClass.getMethod("name").invoke(state) as? String
        if (stateName == "DESTROYED" || stateName == "RESUMED") return
        val eventCls = Class.forName("androidx.lifecycle.Lifecycle\$Event", true, service.javaClass.classLoader)
        @Suppress("UNCHECKED_CAST")
        val constants = eventCls.enumConstants as Array<out Any>
        val handle = lifecycle.javaClass.getMethod("handleLifecycleEvent", eventCls)
        if (stateName == "INITIALIZED") {
            constants.firstOrNull { (it as Enum<*>).name == "ON_CREATE" }?.let { handle.invoke(lifecycle, it) }
        }
        constants.firstOrNull { (it as Enum<*>).name == "ON_START" }?.let { handle.invoke(lifecycle, it) }
    }
}

/**
 * Fallback licensing binder used when the VM-installed microG Companion service
 * (`com.android.vending.licensing.LicensingService`) is not available.
 *
 * This binder does NOT synthesize a fake LICENSED result — a VM shim cannot
 * establish a genuine store entitlement. Instead, it responds to the
 * `checkLicense` transaction with a clear error (RETRY) so the calling app's
 * licensing library doesn't hang indefinitely, and logs a diagnostic warning
 * that the real licensing service is required.
 */
class LicensingFallbackBinder(private val callerPkg: String) : Binder(), IInterface {

    override fun asBinder(): IBinder = this

    init {
        attachInterface(this, LICENSING_DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(LICENSING_DESCRIPTOR)
            return true
        }

        // ILicensingService.checkLicense (transaction code 1)
        // data: (int policy, IBinder callback, string packageName)
        // The callback is ILicenseResultListener which expects verifyLicense(int result, Bundle extras)
        if (code == 1) {
            var callback: IBinder? = null
            var pkgName = ""
            var policy = 0
            runCatching {
                data.enforceInterface(LICENSING_DESCRIPTOR)
                // Read and discard policy int
                policy = data.readInt()
                callback = data.readStrongBinder()
                pkgName = data.readString().orEmpty()
            }

            VirtualSpaceDebugger.warn(
                "VGMS_HOST",
                "LicensingFallbackBinder: checkLicense from $callerPkg (targetPkg=$pkgName, policy=$policy) — no microG Companion service available, returning RETRY",
                null,
            )

            // Reply immediately to unblock the caller's transaction
            reply?.writeNoException()

            // Deliver RETRY (2) asynchronously via the callback so the app's
            // LicenseChecker handles it properly (will retry or show retry UI)
            // instead of hanging forever waiting for a response that never comes.
            callback?.let { cb ->
                Thread {
                    runCatching {
                        val p = Parcel.obtain()
                        try {
                            p.writeInterfaceToken("com.android.vending.licensing.ILicenseResultListener")
                            // verifyLicense(int result, Bundle extras)
                            // RETRY = 2 (from Policy.RETRY)
                            p.writeInt(2)
                            p.writeBundle(Bundle())
                            cb.transact(1, p, null, IBinder.FLAG_ONEWAY)
                        } finally {
                            p.recycle()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
            return true
        }

        VirtualSpaceDebugger.warn(
            "VGMS_HOST",
            "LicensingFallbackBinder: unhandled transaction from $callerPkg (code=$code)",
            null,
        )
        return false
    }

    companion object {
        const val LICENSING_DESCRIPTOR = "com.android.vending.licensing.ILicensingService"
    }
}

/**
 * Legacy licensing binder retained for binary/source compatibility only.
 * @deprecated Use LicensingFallbackBinder instead.
 */
@Deprecated("Use LicensingFallbackBinder which responds with RETRY instead of hanging")
class LicensingStubBinder(private val callerPkg: String) : Binder(), IInterface {

    override fun asBinder(): IBinder = this

    init {
        attachInterface(this, LICENSING_DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(LICENSING_DESCRIPTOR)
            return true
        }
        VirtualSpaceDebugger.warn(
            "VGMS_HOST",
            "Rejected legacy synthetic licensing transaction from $callerPkg (code=$code); real service routing is required",
            null,
        )
        return false
    }

    companion object {
        const val LICENSING_DESCRIPTOR = "com.android.vending.licensing.ILicensingService"
    }
}

/**
 * Milestone 34: benign no-op binder for
 * `com.google.android.gms.games.internal.appshortcuts.service.START`.
 */
class AppShortcutsStubBinder : Binder(), IInterface {

    override fun asBinder(): IBinder = this

    init {
        attachInterface(this, APPSHORTCUTS_DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(APPSHORTCUTS_DESCRIPTOR)
            return true
        }
        reply?.writeNoException()
        return true
    }

    companion object {
        const val APPSHORTCUTS_DESCRIPTOR =
            "com.google.android.gms.games.internal.appshortcuts.IAppShortcutsService"
    }
}

/**
 * Milestone 35: benign binder for `com.google.android.play.deku.action.BIND_DEKU_BROKER_SERVICE`
 * (Play integrity/deku broker — Modern Ops binds it and used to get a NULL binder back, then
 * sat frozen until PairIP's watchdog killed the process). The bind now RESOLVES; transactions
 * are answered with an empty success envelope so the caller's pipeline proceeds.
 */
class DekuBrokerStubBinder(private val callerPkg: String) : Binder(), IInterface {

    override fun asBinder(): IBinder = this

    init {
        attachInterface(this, DEKU_BROKER_DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        VirtualSpaceDebugger.log(
            "VGMS_HOST",
            "m35: deku-broker stub served for $callerPkg (code=$code) — empty success reply",
            null,
        )
        reply?.writeNoException()
        return true
    }

    companion object {
        const val DEKU_BROKER_DESCRIPTOR = "com.google.android.play.deku.IDekuBrokerService"
    }
}

