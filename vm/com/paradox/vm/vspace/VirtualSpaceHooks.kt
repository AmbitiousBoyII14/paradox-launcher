/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Message
import android.os.Parcel
import android.os.Parcelable
import android.os.PersistableBundle
import android.os.Process
import android.os.RemoteException
import android.os.storage.StorageVolume
import android.view.ViewGroup
import android.view.WindowManager
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 10-15 Virtual Space Framework Hooks with Real-Time Debugging & Crash Catching:
 *  1. ActivityThread.mH Callback (ClientTransaction mActivityCallbacks & mTransactionItems)
 *  2. VirtualInstrumentation (AppComponentFactory + BootClassLoader + Blank-Window Detector + onException Crash Catcher)
 *  3. IActivityTaskManager + IActivityManager proxy (StubActivity wrapping + callingPackage UID sanitizer)
 *  4. IPackageManager proxy (PackageInfo / ApplicationInfo / ActivityInfo / checkPermission / getPackageUid)
 *  5. IAppOpsService + NotificationManager + JobScheduler + AlarmManager + Clipboard + Autofill UID sanitizers
 */
/**
 * m45: Pure JVM-testable policy for the guest render watchdog.
 *
 * The old watchdog probed once at 1.5s and logged `BLANK_UI` for any empty content view — which
 * mislabelled a perfectly healthy splash (Zombie Catchers `KeyImportActivity`,
 * `contentChildren=0 firstChild=null`, 2026-12-03 00:08:10) and never looked again. A game that
 * then failed to leave its splash produced no further evidence at all.
 *
 * States:
 *  - [CheckState.RENDERED] a non-zero-size child exists (any class — a splash that drew IS drawn).
 *  - [CheckState.SPLASH]   empty at the first probe, and either the class looks like a splash or
 *                          the engine may still be attaching its surface → probe again later.
 *  - [CheckState.STALLED]  still empty at the second probe: the "stuck on loading forever"
 *                          signature, reported loudly instead of silently ignored.
 */
internal object RenderWatchdogPolicy {

    enum class CheckState { RENDERED, SPLASH, STALLED }

    /** Class-name markers of a legitimate pre-game splash / boot screen. */
    val SPLASH_ACTIVITY_MARKERS = listOf(
        "Splash", "Loading", "KeyImport", "Warmup", "Preload", "Boot", "Intro",
        "UnityPlayerActivity", "Startup",
    )

    /** Delay before the first probe / the second (stall-deciding) probe, in milliseconds. */
    const val FIRST_PROBE_MS = 1_500L
    const val SECOND_PROBE_MS = 6_500L

    fun looksLikeSplash(activityClass: String): Boolean =
        SPLASH_ACTIVITY_MARKERS.any { activityClass.contains(it, ignoreCase = true) }

    fun classify(
        activityClass: String,
        childCount: Int,
        firstChildWidth: Int,
        firstChildHeight: Int,
        stage: Int,
    ): CheckState {
        if (childCount > 0 && (firstChildWidth > 0 || firstChildHeight > 0)) return CheckState.RENDERED
        if (stage <= 1) return CheckState.SPLASH
        // A splash-marked activity still gets one more chance only at stage 2; past that it is a stall.
        return CheckState.STALLED
    }
}

object VirtualSpaceHooks {
    private const val LAUNCH_ACTIVITY = 100
    private const val EXECUTE_TRANSACTION = 159

    @Volatile private var installed = false
    @Volatile private var gmsShieldInstalled = false
    private val gmsIsolationCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val virtualJobStore = VirtualJobSchedulerStore<android.app.job.JobInfo>()
    private val virtualJobScheduleCount = AtomicInteger(0)
    @Volatile var proxiedPackageManager: Any? = null

    /**
     * Milestone 23: Pure JVM-testable virtualized in-memory `IJobScheduler` backing store.
     * Prevents Android 14–16 `JobSchedulerService` from crashing guest apps (e.g. Chrome
     * `MinidumpUploadServiceImpl` / WorkManager) with
     * `IllegalArgumentException: uid X cannot schedule job in <guestPkg>`.
     */
    internal class VirtualJobSchedulerStore<T> {
        private val jobs = ConcurrentHashMap<Pair<String, Int>, T>()

        fun schedule(namespace: String?, jobId: Int, job: T): Int {
            jobs[namespace.orEmpty() to jobId] = job
            return 1 // JobScheduler.RESULT_SUCCESS
        }

        fun cancel(namespace: String?, jobId: Int) {
            jobs.remove(namespace.orEmpty() to jobId)
        }

        fun cancelAll() {
            jobs.clear()
        }

        fun cancelAllInNamespace(namespace: String?) {
            val ns = namespace.orEmpty()
            jobs.keys.removeAll { it.first == ns }
        }

        fun getPendingJob(namespace: String?, jobId: Int): T? =
            jobs[namespace.orEmpty() to jobId]

        fun getPendingJobsInNamespace(namespace: String?): List<T> {
            val ns = namespace.orEmpty()
            return jobs.entries.filter { it.key.first == ns }.map { it.value }
        }

        fun getAllPendingJobsByNamespace(): Map<String, List<T>> {
            val out = LinkedHashMap<String, MutableList<T>>()
            for ((key, value) in jobs.entries) {
                out.getOrPut(key.first) { ArrayList() }.add(value)
            }
            return out
        }

        fun getAllPendingJobsFlat(): List<T> = ArrayList(jobs.values)
    }

    /**
     * Milestone 23: Pure JVM-testable classifier for system_server UID/package-ownership
     * rejections thrown across Android 14–16 system services (JobScheduler, AppWidget, Shortcut,
     * Alarm, Notification, etc.).
     */
    internal fun isRecoverableUidPackageMismatch(target: Throwable): Boolean {
        if (target is SecurityException) return true
        val msg = target.message.orEmpty()
        if (target is RemoteException &&
            (msg.contains("verifyCallingPackage", ignoreCase = true) ||
                msg.contains("SecurityException", ignoreCase = true))
        ) {
            return true
        }
        if (target is IllegalArgumentException &&
            (msg.contains("cannot schedule job", ignoreCase = true) ||
                msg.contains("does not belong to", ignoreCase = true) ||
                msg.contains("package name mismatch", ignoreCase = true) ||
                msg.contains("unknown package", ignoreCase = true) ||
                msg.contains("not owned by", ignoreCase = true))
        ) {
            return true
        }
        return false
    }

    private val VM_AUTO_GRANTED_STORAGE_PERMS = setOf(
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        "android.permission.ACCESS_MEDIA_LOCATION",
    )

    private val STORAGE_OP_CODES: Set<Int> by lazy {
        val codes = linkedSetOf(59, 60, 81, 83, 85, 87, 92, 110)
        val opNames = listOf(
            "android:manage_external_storage",
            "android:read_external_storage",
            "android:write_external_storage",
            "android:legacy_storage",
            "android:read_media_audio",
            "android:read_media_video",
            "android:read_media_images",
            "android:manage_media",
        )
        val strOpToOp = VirtualSpaceReflect.findMethod(AppOpsManager::class.java, "strOpToOp", String::class.java)
        if (strOpToOp != null) {
            for (name in opNames) {
                runCatching {
                    val code = VirtualSpaceReflect.invoke(null, strOpToOp, name) as? Int
                    if (code != null && code >= 0) codes += code
                }
            }
        }
        codes
    }

    private val VM_AUTO_GRANTED_ACCOUNT_PERMS = setOf(
        "android.permission.GET_ACCOUNTS",
        "android.permission.MANAGE_ACCOUNTS",
        "android.permission.AUTHENTICATE_ACCOUNTS",
        "android.permission.USE_CREDENTIALS",
        "android.permission.ACCOUNT_MANAGER",
        "android.permission.INTERACT_ACROSS_USERS",
        "android.permission.INTERACT_ACROSS_USERS_FULL",
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.RECEIVE_BOOT_COMPLETED",
        "android.permission.FAKE_PACKAGE_SIGNATURE",
        "android.permission.USE_BIOMETRIC",
        "android.permission.USE_FINGERPRINT",
        "com.google.android.providers.gsf.permission.READ_GSERVICES",
        "com.google.android.providers.gsf.permission.WRITE_GSERVICES",
    )


    /**
     * v2.11: a value the caller's AIDL can actually accept for a swallowed service call.
     *
     * `startService` answers with a ComponentName (or null), `bindService` with a boolean. Getting the
     * type wrong is not a soft error: an Integer where a ComponentName is expected raises inside GMS,
     * escapes through Instrumentation.onException, and kills the hosted process.
     */
    internal fun swallowedServiceReturn(returnType: Class<*>?, intent: Intent?): Any? = when {
        returnType == java.lang.Boolean.TYPE || returnType == java.lang.Boolean::class.java -> true
        returnType == ComponentName::class.java -> intent?.component
        returnType == java.lang.Integer.TYPE || returnType == java.lang.Integer::class.java -> 1
        returnType == Void.TYPE -> null
        else -> null
    }

    internal const val ACTION_CUSTOM_TABS_SERVICE = "android.support.customtabs.action.CustomTabsService"
    internal const val EXTRA_CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION"
    internal const val INTENT_SENDER_ACTIVITY = 2

    internal val KNOWN_BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.opera.mini.native",
        "com.opera.mini.native.beta",
        "com.opera.browser",
        "com.opera.browser.beta",
        "com.opera.gx",
        "com.opera.touch",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.sec.android.app.sbrowser",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.UCMobile.intl",
        "com.uc.browser.en",
        "com.vivo.browser",
        "com.heytap.browser",
        "com.coloros.browser",
        "com.mi.globalbrowser",
        "com.android.browser",
        "com.huawei.browser",
        "com.kiwibrowser.browser",
        "com.yandex.browser",
        "mark.via.gp",
        "org.chromium.webview_shell",
    )

    internal fun isGuestBrowserApp(
        guestPkg: String,
        actionIndex: ApkIntentFilterParser.ComponentActionIndex?,
    ): Boolean {
        if (guestPkg in KNOWN_BROWSER_PACKAGES) return true
        return actionIndex?.isBrowserApp() == true
    }

    internal fun isPendingIntentActivityType(senderType: Int): Boolean =
        senderType == INTENT_SENDER_ACTIVITY

    /**
     * Pure JVM-testable guard: only rewrite Activity `PendingIntent`s (`getIntentSender*`) inside
     * guest UI processes (`:vp0..:vp3`), never inside background `:vgms` / `:vc0..:vc7` service
     * processes (prevents `:vgms` `GamesSignInActivity` PendingIntents from targeting an
     * unbootstrapped `StubActivityP0`).
     */
    internal fun isPendingIntentRewriteAllowedForProcess(processName: String?): Boolean {
        val proc = processName.orEmpty()
        if (VirtualSpaceRuntime.isMicroGHostProcess(proc)) return false
        if (VirtualSpaceRuntime.isChildProcess(proc)) return false
        return true
    }

    internal fun isCustomTabsServiceAction(action: String?): Boolean =
        action == ACTION_CUSTOM_TABS_SERVICE

    /**
     * Pure JVM-testable containment rule: decides whether an outgoing Activity Intent from a guest
     * app would escape out to a host phone browser (e.g. host Opera Mini, host Chrome, vivo Browser)
     * and must instead be routed into Paradox VM's isolated `VirtualBrowserActivity`.
     */
    internal fun shouldRouteToVirtualBrowser(
        action: String?,
        scheme: String?,
        targetPkg: String?,
        hasCustomTabsSession: Boolean,
        guestPkg: String,
        guestIsBrowser: Boolean,
    ): Boolean {
        val pkg = targetPkg?.trim().orEmpty()
        if (pkg.isNotEmpty() && pkg == guestPkg) return false
        val sch = scheme?.trim()?.lowercase().orEmpty()
        val act = action?.trim().orEmpty()
        val isHttp = sch == "http" || sch == "https"

        if (isHttp && (act == Intent.ACTION_VIEW || act == "android.nfc.action.NDEF_DISCOVERED" || act.isEmpty() || hasCustomTabsSession)) {
            // Let an active VM browser app (e.g. VM Chrome / VM Opera Beta) handle its OWN implicit
            // http/https intents inside :vpX; route all non-browser guests (e.g. DeepSeek OAuth)
            // and any explicit targeting of a DIFFERENT host browser into VirtualBrowserActivity!
            if (guestIsBrowser && pkg.isEmpty()) return false
            return true
        }
        if (hasCustomTabsSession && pkg != guestPkg) {
            return true
        }
        if (pkg.isNotEmpty() && pkg != guestPkg && pkg in KNOWN_BROWSER_PACKAGES &&
            (isHttp || act == Intent.ACTION_VIEW || act == Intent.ACTION_MAIN || act.isEmpty())
        ) {
            return true
        }
        return false
    }

    private val guestComponentStates = ConcurrentHashMap<String, Int>()

    private val LIBCORE_PATH_METHODS = setOf(
        "access", "chmod", "chown", "lchown", "listxattr", "lstat",
        "mkdir", "mkfifo", "open", "readlink", "realpath", "remove",
        "rename", "rmdir", "stat", "statvfs", "symlink", "unlink", "link",
    )

    /**
     * Protects running guest apps from async Google Play Services / Firebase Dynamite
     * SecurityExceptions ("Unknown calling package name '<guestPkg>'") posted to the main Looper.
     * Genuine app crashes are immediately re-thrown to the Crash Catcher as normal.
     */
    fun installMainLooperGmsShield(context: Context) {
        if (gmsShieldInstalled) return
        gmsShieldInstalled = true
        val appCtx = context.applicationContext
        Handler(Looper.getMainLooper()).post {
            while (true) {
                try {
                    Looper.loop()
                    return@post
                } catch (t: Throwable) {
                    if (isRecoverableGmsSecurityException(t)) {
                        val root = VirtualSpaceDebugger.rootCause(t)
                        VirtualSpaceDebugger.warn(
                            "GMS_SHIELD",
                            "Suppressed async GMS/UID SecurityException on main Looper so guest stays alive: ${root.message}",
                            appCtx,
                        )
                        continue
                    }
                    throw t
                }
            }
        }
    }

    internal fun isRecoverableGmsSecurityException(t: Throwable): Boolean {
        val root = VirtualSpaceDebugger.rootCause(t)
        if (root !is SecurityException && t !is SecurityException) return false
        val msg = "${t.message.orEmpty()} ${root.message.orEmpty()}".lowercase()
        if ("unknown calling package name" in msg) return true
        if ("does not belong to" in msg || "uid" in msg && "does not match" in msg) {
            val stackText = t.stackTraceToString().lowercase()
            if ("com.google.android.gms" in stackText || "dynamite_" in stackText || "firebase" in stackText) {
                return true
            }
        }
        val stackText = t.stackTraceToString().lowercase()
        return "dynamite_measurement" in stackText || "com.google.android.gms.dynamite" in stackText
    }

    @Synchronized
    fun installAllHooks(context: Context) {
        if (installed) return
        VirtualSpaceRuntime.unlockHiddenApis()
        val hooked = ArrayList<String>()
        fun tryHook(name: String, block: () -> Boolean) {
            runCatching {
                if (block()) hooked += name
            }.onFailure { err ->
                VirtualSpaceDebugger.warn("HOOK", "$name hook failed: ${err.javaClass.simpleName}: ${err.message}", context)
            }
        }
        tryHook("mH") { hookActivityThreadH(context) }
        tryHook("Instrumentation") { hookInstrumentation(context) }
        tryHook("ATMS") { hookActivityTaskManager(context) }
        tryHook("AMS") { hookActivityManager(context) }
        tryHook("PM") { hookPackageManager(context) }

        // Global ServiceManager.sCache Binder Hooks — apply across EVERY ContextImpl (Application + all Activities!)
        val smServices = listOf(
            Triple(Context.APP_OPS_SERVICE, "com.android.internal.app.IAppOpsService", false),
            Triple("mount", "android.os.storage.IStorageManager", true),
            Triple(Context.LAUNCHER_APPS_SERVICE, "android.content.pm.ILauncherApps", true),
            Triple("shortcut", "android.content.pm.IShortcutService", true),
            Triple(Context.APPWIDGET_SERVICE, "com.android.internal.appwidget.IAppWidgetService", true),
            Triple(Context.NOTIFICATION_SERVICE, "android.app.INotificationManager", true),
            Triple(Context.JOB_SCHEDULER_SERVICE, "android.app.job.IJobScheduler", true),
            Triple(Context.ALARM_SERVICE, "android.app.IAlarmManager", true),
            Triple(Context.CLIPBOARD_SERVICE, "android.content.IClipboard", true),
            Triple("autofill", "android.view.autofill.IAutoFillManager", true),
            Triple(Context.USAGE_STATS_SERVICE, "android.app.usage.IUsageStatsManager", true),
            Triple(Context.AUDIO_SERVICE, "android.media.IAudioService", true),
            Triple(Context.LOCATION_SERVICE, "android.location.ILocationManager", true),
            Triple(Context.MEDIA_SESSION_SERVICE, "android.media.session.ISessionManager", true),
            Triple(Context.USER_SERVICE, "android.os.IUserManager", true),
            Triple(Context.POWER_SERVICE, "android.os.IPowerManager", true),
            Triple(Context.CONNECTIVITY_SERVICE, "android.net.IConnectivityManager", true),
            Triple(Context.WIFI_SERVICE, "android.net.wifi.IWifiManager", true),
            Triple(Context.INPUT_METHOD_SERVICE, "com.android.internal.view.IInputMethodManager", true),
            Triple(Context.DEVICE_POLICY_SERVICE, "android.app.admin.IDevicePolicyManager", true),
            Triple("vibrator_manager", "android.os.IVibratorManagerService", true),
            Triple(Context.VIBRATOR_SERVICE, "android.os.IVibratorService", true),
            // Milestone 14: Fix DeepSeek (ILocaleManager), Claude (IRestrictionsManager),
            // Play Store (IContentService / GservicesProvider), and Android 13-16 protected managers.
            Triple("locale", "android.app.ILocaleManager", true),
            Triple(Context.RESTRICTIONS_SERVICE, "android.content.IRestrictionsManager", true),
            Triple("content", "android.content.IContentService", true),
            Triple("grammatical_inflection", "android.app.IGrammaticalInflectionManager", true),
            Triple("game", "android.app.IGameManagerService", true),
            Triple("domain_verification", "android.content.pm.verify.domain.IDomainVerificationManager", true),
            Triple("sensor_privacy", "android.hardware.ISensorPrivacyManager", true),
            Triple(Context.TELECOM_SERVICE, "com.android.internal.telecom.ITelecomService", true),
            Triple(Context.DROPBOX_SERVICE, "com.android.internal.os.IDropBoxManagerService", true),
            Triple(Context.SEARCH_SERVICE, "android.app.ISearchManager", true),
            // Milestone 20: Fix Chrome (IRoleManager default-browser check), Opera Beta
            // (IStatusBarService TileService.requestListeningState), and Chromium browser
            // web-browsing/autofill/translate/media/print/biometric system services on Android 14-16.
            Triple("role", "android.app.role.IRoleManager", true),
            Triple("statusbar", "com.android.internal.statusbar.IStatusBarService", true),
            // Milestone 21: Hook "auth" (IAuthService — called by BiometricManager.canAuthenticate in Chrome!)
            Triple("auth", "android.hardware.biometrics.IAuthService", true),
            Triple("biometric", "android.hardware.biometrics.IBiometricService", true),
            Triple("fingerprint", "android.hardware.fingerprint.IFingerprintService", true),
            Triple("trust", "android.app.trust.ITrustManager", true),
            Triple("netstats", "android.net.INetworkStatsService", true),
            Triple("netpolicy", "android.net.INetworkPolicyManager", true),
            Triple("bluetooth_manager", "android.bluetooth.IBluetoothManager", true),
            Triple("usb", "android.hardware.usb.IUsbManager", true),
            Triple("nfc", "android.nfc.INfcAdapter", true),
            Triple("media_router", "android.media.IMediaRouterService", true),
            Triple("print", "android.print.IPrintManager", true),
            Triple("voiceinteraction", "com.android.internal.app.IVoiceInteractionManagerService", true),
            Triple("speech_recognition", "android.speech.IRecognitionServiceManager", true),
            Triple("content_capture", "android.view.contentcapture.IContentCaptureManager", true),
            Triple("translation", "android.view.translation.ITranslationManager", true),
            Triple("uimode", "android.app.IUiModeManager", true),
            Triple("wallpaper", "android.app.IWallpaperManager", true),
            Triple("crossprofileapps", "android.content.pm.ICrossProfileApps", true),
            Triple("companiondevice", "android.companion.ICompanionDeviceManager", true),
            Triple("device_identifiers", "android.os.IDeviceIdentifiersPolicyService", true),
            Triple("platform_compat", "com.android.internal.compat.IPlatformCompat", true),
        )
        for ((svcName, ifaceName, swallow) in smServices) {
            tryHook("SM:$svcName") { hookServiceManagerBinder(svcName, ifaceName, swallow) }
        }

        // 100% Isolated VM VirtualAccountManager (ZERO host phone Gmail/Google account leakage!)
        tryHook("VirtualAccount") { VirtualAccountManager.installHooks(context) }

        // Milestone 16: Block Android 14-16 CredentialManager from leaking host phone Gmail accounts
        if (Build.VERSION.SDK_INT >= 34) {
            tryHook("CredentialMgr") { hookCredentialManager(context) }
        }
        // Milestone 16-17: Hook IPermissionManager + IPermissionChecker and disable API 34-36
        // in-process permission caches so microG Self-Check & :vgms see VM permissions granted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tryHook("PermissionMgr") { hookPermissionManager(context) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            tryHook("PermissionChecker") { hookPermissionChecker(context) }
        }

        // Virtual VM isolated storage & Libcore.os path redirection + cached SettingsProvider sanitization
        tryHook("StorageMgr") { hookStorageManager(context) }
        tryHook("LibcoreOs") { hookLibcoreOs(context) }
        tryHook("Providers") { hookCachedContentProviders() }

        // Also patch already-instantiated static/host manager singletons
        tryHook("WindowMgr") { hookWindowManager(context) }
        tryHook("AppOps") { hookAppOps(context) }
        tryHook("ContentService") { hookStaticServiceField("android.content.ContentResolver", "sContentService", "android.content.IContentService", swallowSecEx = true) }
        tryHook("Notification") { hookStaticServiceField("android.app.NotificationManager", "sService", "android.app.INotificationManager", swallowSecEx = true) }
        tryHook("Restrictions") { hookSystemServiceField(context, Context.RESTRICTIONS_SERVICE, "mService", "android.content.IRestrictionsManager", swallowSecEx = true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tryHook("Role") { hookSystemServiceField(context, "role", "mService", "android.app.role.IRoleManager", swallowSecEx = true) }
            tryHook("BiometricAuth") { hookSystemServiceField(context, "biometric", "mService", "android.hardware.biometrics.IAuthService", swallowSecEx = true) }
        }
        tryHook("StatusBar") { hookSystemServiceField(context, "statusbar", "mService", "com.android.internal.statusbar.IStatusBarService", swallowSecEx = true) }
        tryHook("AppWidget") { hookSystemServiceField(context, Context.APPWIDGET_SERVICE, "mService", "com.android.internal.appwidget.IAppWidgetService", swallowSecEx = true) }
        tryHook("Shortcut") { hookSystemServiceField(context, "shortcut", "mService", "android.content.pm.IShortcutService", swallowSecEx = true) }
        if (Build.VERSION.SDK_INT >= 33) {
            tryHook("Locale") { hookSystemServiceField(context, "locale", "mService", "android.app.ILocaleManager", swallowSecEx = true) }
        }
        tryHook("LauncherApps") { hookSystemServiceField(context, Context.LAUNCHER_APPS_SERVICE, "mService", "android.content.pm.ILauncherApps", swallowSecEx = true) }
        tryHook("JobScheduler") { hookSystemServiceField(context, Context.JOB_SCHEDULER_SERVICE, "mBinder", "android.app.job.IJobScheduler", swallowSecEx = true) }
        tryHook("Alarm") { hookSystemServiceField(context, Context.ALARM_SERVICE, "mService", "android.app.IAlarmManager", swallowSecEx = true) }
        tryHook("Clipboard") { hookSystemServiceField(context, Context.CLIPBOARD_SERVICE, "mService", "android.content.IClipboard", swallowSecEx = true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            tryHook("Autofill") { hookSystemServiceField(context, "autofill", "mService", "android.view.autofill.IAutoFillManager", swallowSecEx = true) }
        }
        // m45: guest-process abort breadcrumbs (see installGuestAbortBreadcrumbs)
        tryHook("AbortBreadcrumb") { installGuestAbortBreadcrumbs(context) }
        installed = true
        VirtualSpaceDebugger.log("HOOK", "Installed ${hooked.size} hooks (API ${Build.VERSION.SDK_INT}): ${hooked.joinToString(",")}", context)
    }

    // -------------------------------------------------------------------------
    // 1b. Guest abort breadcrumbs (m45)
    // -------------------------------------------------------------------------
    /**
     * Milestone 45: native aborts inside a guest Unity/PairIP process frequently die with
     * SIGKILL and WITHOUT a tombstone stream, so the crash file cannot say where the guest
     * stopped (observed: Takashi, RSS 284MB, empty tombstone). This hook records the last
     * guest-side fatal event to disk before the process disappears:
     *
     *  1. `Thread.setDefaultUncaughtExceptionHandler` wrapper — any uncaught guest exception
     *     (including the VMP `name == null` class of failures) names the failing thread.
     *  2. `Unsafe.fatalError` / `Runtime.halt` / `Intrinsics`-style self-kill paths are NOT
     *     intercepted (they bypass Java entirely); in those cases the breadcrumb is simply
     *     absent, which is itself a useful signal.
     *
     * The handler stays passive: it records and then delegates, so guest semantics do not change.
     */
    @SuppressLint("PrivateApi")
    private fun installGuestAbortBreadcrumbs(context: Context): Boolean {
        val existing = Thread.getDefaultUncaughtExceptionHandler()
        if (existing is GuestAbortBreadcrumbHandler) return true
        Thread.setDefaultUncaughtExceptionHandler(GuestAbortBreadcrumbHandler(context.applicationContext, existing))
        return true
    }

    private class GuestAbortBreadcrumbHandler(
        private val context: Context,
        private val delegate: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching {
                val guest = VirtualSpaceRuntime.activeGuest
                if (guest != null || VirtualSpaceRuntime.isVirtualProcess(VirtualSpaceDebugger.currentProcessTag())) {
                    val root = VirtualSpaceDebugger.rootCause(e)
                    val top = e.stackTrace.firstOrNull()
                    val where = if (top != null) "${top.className}.${top.methodName}:${top.lineNumber}" else "?"
                    VirtualSpaceDebugger.noteGuestNativeAbort(
                        context,
                        guest?.packageName ?: "unknown",
                        "uncaught on thread '${t.name}': ${root.javaClass.name}: ${root.message.orEmpty().take(200)} @ $where" +
                            if (VirtualSpaceDebugger.isObfuscatedMemberNameFailure(root)) {
                                " [obfuscated-member-name: guest VMP/anti-tamper class rewrite]"
                            } else "",
                    )
                }
            }
            // Never swallow: keep the exact previous behaviour of the chain.
            delegate?.uncaughtException(t, e)
        }
    }

    // -------------------------------------------------------------------------
    // 1. ActivityThread.mH Handler.Callback
    // -------------------------------------------------------------------------
    @SuppressLint("PrivateApi")
    private fun hookActivityThreadH(context: Context): Boolean {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(atClass, "currentActivityThread")) ?: return false
        val mH = VirtualSpaceReflect.getField(at, "mH") as? Handler ?: return false
        val prev = VirtualSpaceReflect.getField(mH, "mCallback") as? Handler.Callback

        val cb = Handler.Callback { msg ->
            runCatching {
                when (msg.what) {
                    EXECUTE_TRANSACTION -> unwrapClientTransaction(context, msg)
                    LAUNCH_ACTIVITY -> unwrapLegacyLaunch(context, msg)
                }
            }.onFailure { err ->
                val g = VirtualSpaceRuntime.activeGuest
                VirtualSpaceDebugger.recordCrash(context, g?.label ?: "Guest", g?.packageName ?: "", "ActivityThread.mH(${msg.what})", err)
            }
            prev?.handleMessage(msg) ?: false
        }
        return VirtualSpaceReflect.setField(mH, "mCallback", cb)
    }

    @Suppress("DEPRECATION")
    private fun unwrapClientTransaction(context: Context, msg: Message) {
        val tx = msg.obj ?: return
        val items = ArrayList<Any>()
        (VirtualSpaceReflect.getField(tx, "mActivityCallbacks") as? List<*>)?.filterNotNull()?.let { items.addAll(it) }
        (VirtualSpaceReflect.getField(tx, "mTransactionItems") as? List<*>)?.filterNotNull()?.let { items.addAll(it) }

        for (item in items) {
            val name = item.javaClass.name
            if (name == "android.app.servertransaction.LaunchActivityItem") {
                val stubIntent = VirtualSpaceReflect.getField(item, "mIntent") as? Intent ?: continue
                stubIntent.setExtrasClassLoader(VirtualSpaceRuntime::class.java.classLoader)
                val targetIntent = stubIntent.getParcelableExtra<Intent>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT) ?: continue
                val parceledInfo = stubIntent.getParcelableExtra<ActivityInfo>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_ACTIVITY_INFO)
                val guest = VirtualSpaceRuntime.activeGuest

                // Milestone 26+27: NEVER unwrap a cross-guest stub inside a slot that cannot load the
                // target class — the target's ClassLoader is unavailable there and replacing the
                // intent either drops the launch or crashes the guest with ClassNotFoundException
                // (log 2026-12-01 09:49:23: ConsentSignInActivity unwrapped inside Takashi's slot).
                // Keep the stub intent intact; BaseStubActivity either bootstraps the target guest
                // (empty slot) or relaunches it via the trampoline (busy slot)!
                val crossGuestTargetPkg = stubIntent.getStringExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_GUEST_PKG)
                val keepIntact = keepCrossGuestStubIntact(
                    extraGuestPkg = crossGuestTargetPkg,
                    hostGuestPkg = guest?.packageName,
                    targetCompPkg = targetIntent.component?.packageName.orEmpty(),
                    targetClass = targetIntent.component?.className.orEmpty(),
                    hostGuestHasClass = guest?.activities?.containsKey(targetIntent.component?.className.orEmpty()) == true,
                )
                if (keepIntact) {
                    VirtualSpaceDebugger.log(
                        "TX",
                        "Cross-guest stub kept intact (host guest=${guest?.packageName.orEmpty()}, target=$crossGuestTargetPkg, class=${targetIntent.component?.className})",
                        context,
                    )
                    continue
                }

                // Propagate any PendingIntent fillInIntent data merged onto the outer stubIntent
                if (targetIntent.data == null && stubIntent.data != null) {
                    targetIntent.setDataAndType(stubIntent.data, stubIntent.type)
                }

                // Prefer live in-memory ActivityInfo (preserves ALL patched ApplicationInfo, splits, dataDir, theme!)
                // Also resolve <activity-alias> names (e.g. Chrome's com.google.android.apps.chrome.Main)
                val rawTargetClass = targetIntent.component?.className.orEmpty()
                val targetClassName = VirtualSpaceRuntime.resolveGuestActivityAlias(rawTargetClass) ?: rawTargetClass
                if (targetClassName.isNotBlank() && targetClassName != rawTargetClass && guest != null) {
                    targetIntent.component = ComponentName(guest.packageName, targetClassName)
                }
                val resolvedInfo = guest?.activities?.get(targetClassName)
                    ?: guest?.let { VirtualSpaceRuntime.resolveActivityInGuest(targetIntent) }
                    ?: parceledInfo

                if (guest != null) {
                    targetIntent.setExtrasClassLoader(guest.classLoader)
                    ensureGuestRegisteredInActivityThread(guest)
                }
                VirtualSpaceReflect.setField(item, "mIntent", targetIntent)
                if (resolvedInfo != null) {
                    if (guest != null) {
                        resolvedInfo.applicationInfo = guest.applicationInfo
                        resolvedInfo.packageName = guest.packageName
                        resolvedInfo.processName = guest.applicationInfo.processName
                    }
                    VirtualSpaceReflect.setField(item, "mInfo", resolvedInfo)
                }
                VirtualSpaceDebugger.log(
                    "TX",
                    "LaunchActivityItem unwrapped -> $targetClassName (theme=0x${Integer.toHexString(resolvedInfo?.themeResource ?: 0)})",
                    context,
                )
            } else if (name == "android.app.servertransaction.NewIntentItem") {
                @Suppress("UNCHECKED_CAST")
                val intents = VirtualSpaceReflect.getField(item, "mIntents") as? MutableList<Any> ?: continue
                for (i in intents.indices) {
                    val origObj = intents[i]
                    val ri = origObj as? Intent ?: continue
                    ri.setExtrasClassLoader(VirtualSpaceRuntime::class.java.classLoader)
                    val inner = ri.getParcelableExtra<Intent>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT)
                    if (inner != null) {
                        if (inner.data == null && ri.data != null) {
                            inner.setDataAndType(ri.data, ri.type)
                        }
                        val guest = VirtualSpaceRuntime.activeGuest
                        if (guest != null) inner.setExtrasClassLoader(guest.classLoader)
                        // Android's ActivityThread.deliverNewIntents casts every element of mIntents
                        // to com.android.internal.content.ReferrerIntent (not plain Intent)!
                        // Re-wrapping prevents Opera beta & singleTask browser ClassCastExceptions.
                        intents[i] = wrapAsReferrerIntent(inner, origObj)
                        VirtualSpaceDebugger.log("TX", "NewIntentItem unwrapped -> ${inner.component?.className}", context)
                    }
                }
            } else if (name == "android.app.servertransaction.ActivityResultItem") {
                // Ensure guest ActivityResult Intents (such as SignInHubActivity receiving microG
                // SignInAccount/GoogleSignInAccount) unparcel using the guest app's ClassLoader!
                val guest = VirtualSpaceRuntime.activeGuest
                if (guest != null) {
                    val resultList = VirtualSpaceReflect.getField(item, "mResultInfoList") as? List<*>
                    if (resultList != null) {
                        for (resInfo in resultList) {
                            if (resInfo == null) continue
                            val dataIntent = VirtualSpaceReflect.getField(resInfo, "mData") as? Intent
                            dataIntent?.setExtrasClassLoader(guest.classLoader)
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun wrapAsReferrerIntent(inner: Intent, original: Any): Any {
        return runCatching {
            val refCls = Class.forName("com.android.internal.content.ReferrerIntent")
            if (refCls.isInstance(inner)) return inner
            val referrer = if (refCls.isInstance(original)) {
                VirtualSpaceReflect.getField(original, "mReferrer") as? String
            } else {
                VirtualSpaceRuntime.activeGuest?.packageName
            }
            val ctor = refCls.getConstructor(Intent::class.java, String::class.java)
            ctor.newInstance(inner, referrer)
        }.getOrDefault(inner)
    }

    @Suppress("DEPRECATION")
    private fun unwrapLegacyLaunch(context: Context, msg: Message) {
        val record = msg.obj ?: return
        val stubIntent = VirtualSpaceReflect.getField(record, "intent") as? Intent ?: return
        stubIntent.setExtrasClassLoader(VirtualSpaceRuntime::class.java.classLoader)
        val targetIntent = stubIntent.getParcelableExtra<Intent>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT) ?: return
        val guest = VirtualSpaceRuntime.activeGuest
        val resolvedInfo = guest?.activities?.get(targetIntent.component?.className.orEmpty())
            ?: stubIntent.getParcelableExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_ACTIVITY_INFO)
        VirtualSpaceReflect.setField(record, "intent", targetIntent)
        if (resolvedInfo != null) VirtualSpaceReflect.setField(record, "activityInfo", resolvedInfo)
        VirtualSpaceDebugger.log("TX", "Legacy LAUNCH_ACTIVITY unwrapped -> ${targetIntent.component?.className}", context)
    }

    @SuppressLint("PrivateApi")
    private fun ensureGuestRegisteredInActivityThread(guest: VirtualSpaceRuntime.LoadedGuestApp) {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(atClass, "currentActivityThread")) ?: return
        @Suppress("UNCHECKED_CAST")
        val mPackages = VirtualSpaceReflect.getField(at, "mPackages") as? MutableMap<String, WeakReference<Any>>
        mPackages?.put(guest.packageName, WeakReference(guest.loadedApk))
    }

    // -------------------------------------------------------------------------
    // 2. VirtualInstrumentation (Isolated Instantiation + Blank-UI Detector + Real-Time Crash Catcher)
    // -------------------------------------------------------------------------
    @SuppressLint("PrivateApi")
    private fun hookInstrumentation(context: Context): Boolean {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(atClass, "currentActivityThread")) ?: return false
        val orig = VirtualSpaceReflect.getField(at, "mInstrumentation") as? Instrumentation ?: return false
        if (orig is VirtualInstrumentation) return true
        return VirtualSpaceReflect.setField(at, "mInstrumentation", VirtualInstrumentation(context.applicationContext, orig))
    }

    private class VirtualInstrumentation(
        private val hostContext: Context,
        private val base: Instrumentation,
    ) : Instrumentation() {

        private val mainHandler = Handler(Looper.getMainLooper())

        override fun newActivity(cl: ClassLoader?, className: String?, intent: Intent?): Activity {
            val guest = VirtualSpaceRuntime.activeGuest
            if (guest != null && className != null && !className.startsWith("com.paradox.vm.vspace.")) {
                val resolvedClassName = VirtualSpaceRuntime.resolveGuestActivityAlias(className) ?: className

                // Milestone 28/29: NEVER try a *game* guest ClassLoader for microG / GMS UI classes.
                // Guest APKs (Takashi, Modern Ops, Unity) do not contain
                // org.microg.gms.auth.consent.ConsentSignInActivity — loading them
                // causes ClassNotFoundException → crash → SIGKILL.
                // BUT when the active guest *is* microG itself (FRESH_STUB bootstrap
                // into :vpN), we MUST load the real ConsentSignInActivity from its CL.
                val isMicroGGuest = guest.packageName == VirtualMicroGClient.PKG_GMS ||
                    guest.packageName == VirtualMicroGClient.PKG_VENDING ||
                    guest.packageName == "com.google.android.gsf"
                if (!isMicroGGuest &&
                    (resolvedClassName.startsWith("org.microg.gms.") ||
                        resolvedClassName.startsWith("com.google.android.gms."))
                ) {
                    VirtualSpaceDebugger.warn(
                        "ACTIVITY",
                        "m30: refusing non-microG guest ClassLoader for $resolvedClassName (active=${guest.packageName}) — returning OK-dummy",
                        hostContext,
                    )
                    return object : Activity() {
                        override fun onCreate(savedInstanceState: Bundle?) {
                            super.onCreate(savedInstanceState)
                            window?.setFlags(
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                            )
                            setResult(Activity.RESULT_OK)
                            finish()
                            VirtualSpaceDebugger.log(
                                "ACTIVITY",
                                "m30: GMS/microG dummy Activity auto-OK for $resolvedClassName",
                                hostContext,
                            )
                        }
                    }
                }

                // Keep thread contextClassLoader pointing to guest APK for Coroutines/Compose/ServiceLoader
                Thread.currentThread().contextClassLoader = guest.classLoader

                // 1. Try guest AppComponentFactory.instantiateActivity(...) if present (AndroidX/Hilt/Dagger)
                val acf = guest.appComponentFactory
                if (acf != null) {
                    val mInst = VirtualSpaceReflect.findMethod(
                        acf.javaClass,
                        "instantiateActivity",
                        ClassLoader::class.java,
                        String::class.java,
                        Intent::class.java,
                    )
                    val created = runCatching {
                        VirtualSpaceReflect.invoke(acf, mInst, guest.classLoader, resolvedClassName, intent) as? Activity
                    }.getOrNull()
                    if (created != null) {
                        // Preserve isolatedSplits child ClassLoader (e.g. Chrome split_chrome.apk) on thread
                        created.javaClass.classLoader?.let { Thread.currentThread().contextClassLoader = it }
                        VirtualSpaceDebugger.log("ACTIVITY", "newActivity via AppComponentFactory: $resolvedClassName", hostContext)
                        return created
                    }
                }

                // 2. Direct load from guest BootClassLoader-parented PathClassLoader (or Application's
                //    isolated split ClassLoader if base.apk doesn't hold the Activity class!)
                val direct = runCatching {
                    val actClass = runCatching { guest.classLoader.loadClass(resolvedClassName) }
                        .recoverCatching {
                            val appCl = guest.application?.classLoader
                            if (appCl != null && appCl !== guest.classLoader) {
                                appCl.loadClass(resolvedClassName)
                            } else {
                                throw it
                            }
                        }.getOrThrow()
                    val ctor = actClass.getDeclaredConstructor().apply { isAccessible = true }
                    ctor.newInstance() as Activity
                }
                direct.onSuccess { act ->
                    act.javaClass.classLoader?.let { Thread.currentThread().contextClassLoader = it }
                    VirtualSpaceDebugger.log("ACTIVITY", "newActivity loaded from guest DEX: $resolvedClassName", hostContext)
                    return act
                }.onFailure { err ->
                    VirtualSpaceDebugger.warn(
                        "ACTIVITY",
                        "guestClassLoader.newActivity($resolvedClassName) failed: ${err.javaClass.simpleName}: ${err.message}",
                        hostContext,
                    )
                    // Milestone 28/30: never crash the Unity/game process on ClassNotFound —
                    // return a transparent OK-dummy so the guest can continue.
                    if (err is ClassNotFoundException || err.cause is ClassNotFoundException) {
                        return object : Activity() {
                            override fun onCreate(savedInstanceState: Bundle?) {
                                super.onCreate(savedInstanceState)
                                setResult(Activity.RESULT_OK)
                                finish()
                            }
                        }
                    }
                    throw RuntimeException("Failed to instantiate guest Activity $resolvedClassName", err)
                }
            }
            return base.newActivity(cl, className, intent)
        }

        override fun callActivityOnCreate(activity: Activity?, icicle: Bundle?) {
            if (activity != null) prepareGuestActivity(activity)
            try {
                base.callActivityOnCreate(activity, icicle)
                ParadoxNativeIo.refresh()
                if (activity != null && !activity.javaClass.name.startsWith("com.paradox.vm.vspace.")) {
                    VirtualSpaceDebugger.log("ACTIVITY", "onCreate OK: ${activity.javaClass.name}", hostContext)
                }
            } catch (t: Throwable) {
                reportLifecycleCrash(activity, "onCreate", t)
                throw t
            }
        }

        override fun callActivityOnCreate(activity: Activity?, icicle: Bundle?, persistentState: PersistableBundle?) {
            if (activity != null) prepareGuestActivity(activity)
            try {
                base.callActivityOnCreate(activity, icicle, persistentState)
                ParadoxNativeIo.refresh()
                if (activity != null && !activity.javaClass.name.startsWith("com.paradox.vm.vspace.")) {
                    VirtualSpaceDebugger.log("ACTIVITY", "onCreate(persistable) OK: ${activity.javaClass.name}", hostContext)
                }
            } catch (t: Throwable) {
                reportLifecycleCrash(activity, "onCreate(persistable)", t)
                throw t
            }
        }

        override fun callActivityOnResume(activity: Activity?) {
            try {
                ParadoxNativeIo.refresh()
                base.callActivityOnResume(activity)
                if (activity != null && !activity.javaClass.name.startsWith("com.paradox.vm.vspace.")) {
                    StubActivityRegistry.onGuestActivityResumed(activity.javaClass.name)
                    val guest = VirtualSpaceRuntime.activeGuest
                    val ai = guest?.activities?.get(activity.javaClass.name)
                    val declOrient = ai?.screenOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    if (declOrient != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
                        activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    ) {
                        runCatching { activity.requestedOrientation = declOrient }
                    }
                    VirtualSpaceDebugger.log("ACTIVITY", "onResume OK: ${activity.javaClass.name}", hostContext)
                    scheduleBlankWindowCheck(activity)
                }
            } catch (t: Throwable) {
                reportLifecycleCrash(activity, "onResume", t)
                throw t
            }
        }

        override fun callActivityOnDestroy(activity: Activity?) {
            try {
                base.callActivityOnDestroy(activity)
            } finally {
                if (activity != null && !activity.javaClass.name.startsWith("com.paradox.vm.vspace.")) {
                    StubActivityRegistry.onGuestActivityDestroyed(activity.javaClass.name)
                }
            }
        }

        override fun onException(obj: Any?, e: Throwable?): Boolean {
            if (e != null) {
                val g = VirtualSpaceRuntime.activeGuest
                VirtualSpaceDebugger.recordCrash(
                    context = hostContext,
                    guestLabel = g?.label ?: "Guest",
                    guestPkg = g?.packageName ?: "",
                    stage = "Instrumentation.onException(${obj?.javaClass?.name ?: "unknown"})",
                    throwable = e,
                )
            }
            return base.onException(obj, e)
        }

        private fun reportLifecycleCrash(activity: Activity?, stage: String, t: Throwable) {
            val g = VirtualSpaceRuntime.activeGuest
            VirtualSpaceDebugger.recordCrash(
                context = hostContext,
                guestLabel = g?.label ?: activity?.javaClass?.simpleName ?: "Guest",
                guestPkg = g?.packageName ?: "",
                stage = "${activity?.javaClass?.name ?: "Activity"}.$stage",
                throwable = t,
            )
        }

        /**
         * m45: three-stage render watchdog.
         *
         * The old single 1.5s probe classified a perfectly healthy SplashActivity as
         * `BLANK_UI` (Zombie Catchers: `KeyImportActivity: contentChildren=0 firstChild=null`
         * at 00:08:10.568) and said nothing afterwards, so a game that never transitioned past
         * its splash produced no evidence at all. Now:
         *
         *  - `CheckState.RENDERED`  — a non-zero-size child exists, whatever the class. Naming it
         *                             RENDERED (not "blank") is what removes the wrong diagnosis.
         *  - `CheckState.SPLASH`    — still empty at ~1.5s, but the class smells like a splash /
         *                             loading / key-import screen. Re-probed at 8s.
         *  - `CheckState.STALLED`   — still empty at 8s: this is the "hangs on loading forever"
         *                             signature, and it is now stated as such.
         */
        private fun scheduleBlankWindowCheck(activity: Activity) {
            val weakAct = WeakReference(activity)
            probeWindow(weakAct, stage = 1, delayMs = RenderWatchdogPolicy.FIRST_PROBE_MS)
        }

        private fun probeWindow(weakAct: WeakReference<Activity>, stage: Int, delayMs: Long) {
            mainHandler.postDelayed({
                val act = weakAct.get() ?: return@postDelayed
                if (act.isFinishing || act.isDestroyed) return@postDelayed
                // m46: do not blame this slot for a stall caused by another guest hogging the CPU.
                // In the 2026-12-03 00:54 run, Zombie Catchers' splash probe fired exactly while
                // :vp1 was mid-PairIP-inside-Unity boot and a third slot was spawning — the honest
                // reading is "this probe was starved", not "this app is hung".
                if (stage > 1 && VirtualSpaceRuntime.isDeviceCpuContended(hostContext)) {
                    VirtualSpaceDebugger.log(
                        "UI_SPLASH",
                        "Deferring the stall verdict for ${act.javaClass.simpleName}: " +
                            VirtualSpaceRuntime.describeCpuContention(hostContext) +
                            " — re-probing in 8s instead of declaring a stall",
                        hostContext,
                    )
                    probeWindow(weakAct, stage = stage, delayMs = RenderWatchdogPolicy.SECOND_PROBE_MS)
                    return@postDelayed
                }
                runCatching {
                    val content = act.findViewById<ViewGroup>(android.R.id.content)
                    val childCount = content?.childCount ?: -1
                    val firstChild = if (childCount > 0) content?.getChildAt(0) else null
                    val w = firstChild?.width ?: 0
                    val h = firstChild?.height ?: 0
                    when (
                        classifyRenderState(
                            activityClass = act.javaClass.name,
                            childCount = childCount,
                            firstChildWidth = w,
                            firstChildHeight = h,
                            stage = stage,
                        )
                    ) {
                        RenderWatchdogPolicy.CheckState.RENDERED -> {
                            // m45: a drawn frame clears the slot from LATE_LOADER policing.
                            StubActivityRegistry.RenderTracker.markRendered(VirtualSpaceRuntime.activeSlot)
                            VirtualSpaceDebugger.log(
                                "UI_OK",
                                "${act.javaClass.simpleName} rendered: children=$childCount root=${firstChild?.javaClass?.simpleName} (${w}x${h}) stage=$stage",
                                hostContext,
                            )
                        }

                        RenderWatchdogPolicy.CheckState.SPLASH -> {
                            VirtualSpaceDebugger.log(
                                "UI_SPLASH",
                                "${act.javaClass.simpleName} is still an empty splash at stage=$stage (children=$childCount) — re-probing at 8s",
                                hostContext,
                            )
                            probeWindow(weakAct, stage = 2, delayMs = RenderWatchdogPolicy.SECOND_PROBE_MS)
                        }

                        RenderWatchdogPolicy.CheckState.STALLED -> {
                            // v2.14: say WHO is stuck. The generic message blamed the guest's startup
                            // chain every time; the 13:49 Gmail ANR was in fact a token request holding
                            // the main thread. Name it instead of guessing.
                            val authBusy = runCatching { VirtualMicroGClient.isAuthBridgeBusy() }.getOrDefault(false)
                            VirtualSpaceDebugger.warn(
                                "UI_STALLED",
                                "STALLED ON LOADING: ${act.javaClass.simpleName} has an empty content view " +
                                    "8s after onResume (children=$childCount, hasFocus=${act.hasWindowFocus()}). " +
                                    "The activity never drew its first real frame — " +
                                    (if (authBusy) {
                                        "a Google token request is still in flight on the main thread " +
                                            "(see VGMS_AUTH lines); that, not rendering, is what is blocking it."
                                    } else {
                                        "for a licensed/PairIP guest this is the startup chain (license " +
                                            "bind, Play Games connect, VMP init) not completing, not a " +
                                            "rendering fault."
                                    }),
                                hostContext,
                            )
                            // A guest that never drew anything after 8s of a live process is dead
                            // weight: report it so the user can retry instead of waiting forever.
                            VirtualSpaceDebugger.recordCrash(
                                context = hostContext,
                                guestLabel = VirtualSpaceRuntime.activeGuest?.label ?: act.javaClass.simpleName,
                                guestPkg = VirtualSpaceRuntime.activeGuest?.packageName.orEmpty(),
                                stage = "UI_STALLED_${act.javaClass.simpleName}",
                                throwable = null,
                                extraDetail = "Activity resumed but never rendered a frame within 8s " +
                                    "(empty content view, children=$childCount). Guest startup did not complete.",
                            )
                        }
                    }
                }
            }, delayMs)
        }

        private fun classifyRenderState(
            activityClass: String,
            childCount: Int,
            firstChildWidth: Int,
            firstChildHeight: Int,
            stage: Int,
        ): RenderWatchdogPolicy.CheckState = RenderWatchdogPolicy.classify(
            activityClass = activityClass,
            childCount = childCount,
            firstChildWidth = firstChildWidth,
            firstChildHeight = firstChildHeight,
            stage = stage,
        )

        private fun prepareGuestActivity(activity: Activity) {
            val guest = VirtualSpaceRuntime.activeGuest ?: return
            if (activity.javaClass.name.startsWith("com.paradox.vm.vspace.")) return

            Thread.currentThread().contextClassLoader = guest.classLoader
            VirtualSpaceRuntime.sanitizeContext(activity.baseContext, guest.packageName)

            if (guest.application != null) {
                VirtualSpaceReflect.setField(activity, "mApplication", guest.application)
            }

            // CRITICAL (Android 14-16 AssetManager2::Theme::SetTo consistency):
            // ActivityThread.performLaunchActivity ALREADY binds the Activity's token-scoped guest Resources
            // and applies its manifest theme + AppCompat DayNight overrideConfiguration on ONE AssetManager2.
            // Overwriting activity.mResources with a different Resources instance breaks ThemeOverlay attribute
            // resolution (?attr/actionBarSize, ?attr/actionBarItemBackground) in Toolbar & Material3 TextInputLayout!
            val ai = guest.activities[activity.javaClass.name]
            val themeRes = ai?.themeResource?.takeIf { it != 0 } ?: guest.applicationInfo.theme
            val currentRes = runCatching { activity.resources }.getOrNull()
            val alreadyGuestRes = currentRes != null && (
                (themeRes != 0 && runCatching { currentRes.getResourcePackageName(themeRes) == guest.packageName }.getOrDefault(false)) ||
                    (guest.applicationInfo.icon != 0 && runCatching { currentRes.getResourcePackageName(guest.applicationInfo.icon) == guest.packageName }.getOrDefault(false))
                )
            if (alreadyGuestRes) {
                VirtualSpaceDebugger.log("RES", "${activity.javaClass.simpleName} using native guest Resources (AssetManager2 consistent)", hostContext)
            } else {
                val guestRes: Resources? = guest.resources
                if (guestRes != null) {
                    VirtualSpaceReflect.setField(activity, "mResources", guestRes)
                    // Reset mTheme & mThemeResource so Theme is recreated from the SAME AssetManager2!
                    VirtualSpaceReflect.setField(activity, "mTheme", null)
                    VirtualSpaceReflect.setField(activity, "mThemeResource", 0)
                    if (themeRes != 0) {
                        runCatching { activity.setTheme(themeRes) }
                            .onFailure { VirtualSpaceDebugger.warn("THEME", "setTheme(0x${Integer.toHexString(themeRes)}) failed: ${it.message}", hostContext) }
                    }
                    VirtualSpaceDebugger.log("RES", "${activity.javaClass.simpleName} fallback-bound guest Resources + reset Theme", hostContext)
                }
            }
            // Enforce guest Activity's manifest screenOrientation (Portrait games stay Portrait, Landscape go Landscape!)
            val declOrientation = ai?.screenOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            if (declOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                runCatching {
                    activity.requestedOrientation = declOrientation
                    VirtualSpaceDebugger.log("ORIENT", "${activity.javaClass.simpleName} requestedOrientation=$declOrientation", hostContext)
                }
            }
            // Show the guest app's REAL icon and label in Android Recents instead of Paradox VM!
            @Suppress("DEPRECATION")
            runCatching {
                val td = ActivityManager.TaskDescription(guest.label, guest.iconBitmap)
                activity.setTaskDescription(td)
            }
            runCatching { activity.intent?.setExtrasClassLoader(guest.classLoader) }
        }
    }

    // -------------------------------------------------------------------------
    // 3. IActivityTaskManager (Android 10-15) & IActivityManager Proxy
    // -------------------------------------------------------------------------
    @SuppressLint("PrivateApi")
    private fun hookActivityTaskManager(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val atmClass = VirtualSpaceReflect.findClass("android.app.ActivityTaskManager") ?: return false
        val singleton = VirtualSpaceReflect.getStaticField(atmClass, "IActivityTaskManagerSingleton") ?: return false
        val orig = ensureSingletonInstance(singleton) ?: return false
        val iface = Class.forName("android.app.IActivityTaskManager")
        val proxy = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            AmsInvocationHandler(context.applicationContext, orig),
        )
        return VirtualSpaceReflect.setField(singleton, "mInstance", proxy)
    }

    @SuppressLint("PrivateApi")
    private fun hookActivityManager(context: Context): Boolean {
        val amClass = VirtualSpaceReflect.findClass("android.app.ActivityManager") ?: return false
        val singleton = VirtualSpaceReflect.getStaticField(amClass, "IActivityManagerSingleton") ?: return false
        val orig = ensureSingletonInstance(singleton) ?: return false
        val iface = Class.forName("android.app.IActivityManager")
        val proxy = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            AmsInvocationHandler(context.applicationContext, orig),
        )
        return VirtualSpaceReflect.setField(singleton, "mInstance", proxy)
    }

    private fun ensureSingletonInstance(singleton: Any): Any? {
        val getMethod = VirtualSpaceReflect.findMethod(singleton.javaClass, "get")
        return runCatching { VirtualSpaceReflect.invoke(singleton, getMethod) }.getOrNull()
            ?: VirtualSpaceReflect.getField(singleton, "mInstance")
    }

    private class AmsInvocationHandler(
        private val hostContext: Context,
        private val base: Any,
    ) : InvocationHandler {
        private sealed class ActivityIntentDecision {
            object BlockSilently : ActivityIntentDecision()
            data class Rewritten(val intent: Intent) : ActivityIntentDecision()
            object PassThrough : ActivityIntentDecision()
        }

        private fun buildVirtualBrowserIntent(
            guest: VirtualSpaceRuntime.LoadedGuestApp,
            originalIntent: Intent,
            forceNewTask: Boolean,
        ): Intent {
            val topAct = StubActivityRegistry.topGuestActivityName.orEmpty()
            val topStub = StubActivityRegistry.stubClassForGuestActivity(topAct).orEmpty()
            val schemes = VirtualSpaceRuntime.activeGuestActionIndex?.activitySchemes.orEmpty()
            val schemeKeys = ArrayList<String>(schemes.size)
            val schemeVals = ArrayList<String>(schemes.size)
            schemes.forEach { (k, v) ->
                if (k != "http" && k != "https") {
                    schemeKeys += k
                    schemeVals += v
                }
            }
            return Intent(hostContext, VirtualBrowserActivity::class.java).apply {
                putExtra(VirtualBrowserActivity.EXTRA_URL, originalIntent.dataString.orEmpty())
                putExtra(VirtualBrowserActivity.EXTRA_VM_ID, guest.vmId)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_PKG, guest.packageName)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_LABEL, guest.label)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_SLOT, VirtualSpaceRuntime.activeSlot)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_LAUNCHER, guest.launcherActivity)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_TOP_ACTIVITY, topAct)
                putExtra(VirtualBrowserActivity.EXTRA_CALLER_TOP_STUB, topStub)
                if (schemeKeys.isNotEmpty()) {
                    putStringArrayListExtra(VirtualBrowserActivity.EXTRA_CALLER_SCHEME_KEYS, schemeKeys)
                    putStringArrayListExtra(VirtualBrowserActivity.EXTRA_CALLER_SCHEME_VALS, schemeVals)
                }
                if (forceNewTask || (originalIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        @Suppress("DEPRECATION")
        private fun rewriteOutgoingActivityIntent(
            guest: VirtualSpaceRuntime.LoadedGuestApp,
            intent: Intent,
            isPendingIntent: Boolean,
            tag: String,
        ): ActivityIntentDecision {
            val alreadyWrapped = runCatching {
                intent.hasExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT)
            }.getOrDefault(false)
            val compName = intent.component?.className.orEmpty()
            if (alreadyWrapped || compName.startsWith("com.paradox.vm.vspace.")) {
                return ActivityIntentDecision.PassThrough
            }

            // Never leak out to host Android Settings "All files access" for a guest app!
            val act = intent.action.orEmpty()
            if (!isPendingIntent &&
                (act == "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION" ||
                    act == "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION")
            ) {
                VirtualSpaceDebugger.log("STORAGE", "Blocked host Settings storage redirect ($act) — VM isolated storage already active", hostContext)
                return ActivityIntentDecision.BlockSilently
            }

            // Unwrap ACTION_CHOOSER if its inner EXTRA_INTENT would leak host browsers or guest clones
            if (act == Intent.ACTION_CHOOSER) {
                val inner = runCatching {
                    intent.setExtrasClassLoader(guest.classLoader)
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }.getOrNull()
                if (inner != null) {
                    val innerDecision = rewriteOutgoingActivityIntent(guest, inner, isPendingIntent, "$tag/CHOOSER")
                    if (innerDecision !is ActivityIntentDecision.PassThrough) {
                        return innerDecision
                    }
                }
            }

            // Never leak host phone Gmail accounts through Android's ChooseTypeAndAccountActivity
            // OR host Google Play Services auth/account-picker flows!
            val rawComp = intent.component?.className.orEmpty()
            val rawTargetPkg = intent.component?.packageName ?: intent.`package`.orEmpty()
            if (isBlockedHostAccountPickerIntent(act, rawComp, rawTargetPkg, guest.packageName)) {
                val allowedTypes = runCatching { intent.getStringArrayExtra("allowableAccountTypes") }.getOrNull()
                    // Milestone 25: host Settings.ACTION_ADD_ACCOUNT_SETTINGS carries EXTRA_ACCOUNT_TYPES
                    ?: runCatching { intent.getStringArrayExtra("account_types") }.getOrNull()
                val isGoogleSignIn = act == "com.google.android.gms.auth.GOOGLE_SIGN_IN" ||
                    rawComp.contains("SignIn", ignoreCase = true) ||
                    rawComp.startsWith("com.google.android.gms.auth.api.signin.") ||
                    rawComp.startsWith("com.google.android.gms.signin.")
                var configBytes: ByteArray? = null
                var signInNonce = ""
                if (isGoogleSignIn) {
                    runCatching {
                        intent.setExtrasClassLoader(guest.classLoader)
                        signInNonce = intent.getStringExtra("nonce").orEmpty()
                        val cfg = intent.getParcelableExtra<Parcelable>("config")
                        if (cfg != null) {
                            val p = Parcel.obtain()
                            try {
                                cfg.writeToParcel(p, 0)
                                configBytes = p.marshall()
                            } finally {
                                p.recycle()
                            }
                        }
                    }
                }
                val pickerIntent = Intent(hostContext, VirtualAccountPickerActivity::class.java).apply {
                    putExtra(VirtualAccountPickerActivity.EXTRA_VM_ID, guest.vmId)
                    putExtra(VirtualAccountPickerActivity.EXTRA_IS_GOOGLE_SIGN_IN, isGoogleSignIn)
                    putExtra(VirtualAccountPickerActivity.EXTRA_CALLER_PKG, guest.packageName)
                    putExtra(VirtualAccountPickerActivity.EXTRA_CALLER_APK, guest.apkPath)
                    if (allowedTypes != null) {
                        putExtra(VirtualAccountPickerActivity.EXTRA_ALLOWABLE_TYPES, allowedTypes)
                    }
                    if (configBytes != null) {
                        putExtra(VirtualAccountPickerActivity.EXTRA_CONFIG_BYTES, configBytes)
                    }
                    if (signInNonce.isNotBlank()) {
                        putExtra(VirtualAccountPickerActivity.EXTRA_NONCE, signInNonce)
                    }
                }
                VirtualSpaceDebugger.log(
                    "ACCOUNT",
                    "Redirected host account picker ($act / $rawComp, googleSignIn=$isGoogleSignIn, cfgBytes=${configBytes?.size ?: 0}) -> VirtualAccountPickerActivity (host accounts isolated)",
                    hostContext,
                )
                return ActivityIntentDecision.Rewritten(pickerIntent)
            }

            // Milestone 32: GoogleApiActivity (play-services-basement merge into game APK) is the
            // "Update Google Play services" dialog. Never let the real activity run — wrap as a
            // stub that BaseStubActivity instant-OKs, same as ConsentSignIn.
            if (rawComp.contains("GoogleApiActivity")) {
                val apiAi = ActivityInfo().apply {
                    packageName = guest.packageName
                    name = rawComp.ifBlank { "com.google.android.gms.common.api.GoogleApiActivity" }
                    exported = true
                    enabled = true
                    applicationInfo = guest.applicationInfo
                }
                val wrappedApi = VirtualSpaceRuntime.buildStubLaunchIntent(hostContext, intent, apiAi)
                // m34: prime Play Games auth here too — Modern Ops reaches us via GoogleApiActivity
                // pending-intents, never ConsentSignIn. Primer is capped + deduped per package.
                BaseStubActivity.primePlayGamesAuth(hostContext, guest.packageName, intent)
                VirtualSpaceDebugger.log(
                    tag,
                    "m34: GoogleApiActivity forced to instant-OK stub (suppress update nag)",
                    hostContext,
                )
                return ActivityIntentDecision.Rewritten(wrappedApi)
            }

            // 1. Same-guest Activity resolution (explicit, <activity-alias>, custom scheme, browser self-URL, guest actions)
            val targetAi = VirtualSpaceRuntime.resolveActivityInGuest(intent)
            if (targetAi != null) {
                intent.component = ComponentName(guest.packageName, targetAi.name)
                val wrapped = VirtualSpaceRuntime.buildStubLaunchIntent(hostContext, intent, targetAi)
                VirtualSpaceDebugger.log(tag, "Wrapped guest activity -> ${targetAi.name}", hostContext)
                return ActivityIntentDecision.Rewritten(wrapped)
            }

            // Milestone 26: Cross-guest microG UI launches (org.microg.* Activities such as
            // org.microg.gms.auth.consent.ConsentSignInActivity / org.microg.gms.auth.login.LoginActivity)
            // fired from a guest slot can NEVER resolve inside the active guest and would PassThrough to
            // the HOST (ActivityNotFoundException, or worse — host Play Services UI). Wrap them into a
            // slot stub carrying EXTRA_STUB_TARGET_GUEST_PKG so BaseStubActivity bootstraps the
            // VM-installed microG and shows the REAL consent/login UI inside the VM!
            if (isCrossGuestMicroGUiIntent(rawTargetPkg, rawComp, microGUiInstalledFor(hostContext))) {
                val crossPkg = rawTargetPkg.ifBlank { VirtualMicroGClient.PKG_GMS }
                val crossAi = ActivityInfo().apply {
                    packageName = crossPkg
                    name = rawComp
                    exported = true
                    enabled = true
                    applicationInfo = VirtualSpaceRuntime.externalPackageInfos[crossPkg]?.applicationInfo?.let { src ->
                        android.content.pm.ApplicationInfo(src).apply { packageName = crossPkg }
                    } ?: android.content.pm.ApplicationInfo().apply { packageName = crossPkg }
                }
                val wrappedCross = VirtualSpaceRuntime.buildStubLaunchIntent(hostContext, intent, crossAi)
                    .apply { putExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_GUEST_PKG, crossPkg) }
                VirtualSpaceDebugger.log(
                    tag,
                    "Cross-guest microG UI wrapped -> $rawComp (slot stub bootstraps VM microG)",
                    hostContext,
                )
                return ActivityIntentDecision.Rewritten(wrappedCross)
            }

            // 2. Milestone 21: In-VM Browser / CustomTabs / OAuth Isolation (blocks escape to host Opera Mini / host Chrome!)
            val scheme = intent.data?.scheme?.lowercase()
            val hasCustomTabs = runCatching { intent.hasExtra(EXTRA_CUSTOM_TABS_SESSION) }.getOrDefault(false)
            val guestIsBrowser = isGuestBrowserApp(guest.packageName, VirtualSpaceRuntime.activeGuestActionIndex)
            if (shouldRouteToVirtualBrowser(act, scheme, rawTargetPkg, hasCustomTabs, guest.packageName, guestIsBrowser)) {
                val browserIntent = buildVirtualBrowserIntent(guest, intent, forceNewTask = isPendingIntent)
                VirtualSpaceDebugger.log(
                    "VBROWSER",
                    "Contained $tag browser/OAuth intent (act=$act, targetPkg=$rawTargetPkg, customTabs=$hasCustomTabs, url=${intent.dataString.orEmpty().take(72)}) -> VirtualBrowserActivity",
                    hostContext,
                )
                return ActivityIntentDecision.Rewritten(browserIntent)
            }

            return ActivityIntentDecision.PassThrough
        }

        private fun rewriteIntentArrayInArgs(
            guest: VirtualSpaceRuntime.LoadedGuestApp,
            args: Array<Any?>,
            isPendingIntent: Boolean,
            tag: String,
        ) {
            for (i in args.indices) {
                val arr = args[i] as? Array<*> ?: continue
                if (arr.isEmpty() || arr.none { it is Intent }) continue
                @Suppress("UNCHECKED_CAST")
                val intentArr = arr as Array<Any?>
                // Optional parallel String[] resolvedTypes right after Intent[]
                val resolvedTypes = (args.getOrNull(i + 1) as? Array<*>)
                    ?.takeIf { it.size == intentArr.size && (it.isEmpty() || it.any { e -> e is String } || it.javaClass.componentType == String::class.java) }
                for (j in intentArr.indices) {
                    val elem = intentArr[j] as? Intent ?: continue
                    val decision = rewriteOutgoingActivityIntent(guest, elem, isPendingIntent, "$tag[$j]")
                    if (decision is ActivityIntentDecision.Rewritten) {
                        intentArr[j] = decision.intent
                        if (resolvedTypes != null && j < resolvedTypes.size) {
                            runCatching { java.lang.reflect.Array.set(resolvedTypes, j, null) }
                        }
                    }
                }
                break
            }
        }

        override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
            val guest = VirtualSpaceRuntime.activeGuest
            val mName = method.name
            if ((guest != null || VirtualSpaceRuntime.companionPackages.isNotEmpty()) && args != null &&
                (mName == "checkPermission" || mName == "checkPermissionWithToken")
            ) {
                val perm = args.firstOrNull() as? String
                if (perm != null && (perm in VM_AUTO_GRANTED_STORAGE_PERMS || perm in VM_AUTO_GRANTED_ACCOUNT_PERMS)) {
                    return PackageManager.PERMISSION_GRANTED
                }
            }
            if (guest != null && args != null) {
                // Capture raw ContentProvider authority BEFORE generic guestPkg -> hostPkg rewriting!
                if (mName.startsWith("getContentProvider")) {
                    val rawAuth = extractProviderAuthority(mName, args, VirtualSpaceRuntime.hostPackageName)
                    if (!rawAuth.isNullOrBlank()) {
                        val localEntry = VirtualSpaceRuntime.findLocalProvider(rawAuth)
                        if (localEntry != null) {
                            val holder = buildLocalContentProviderHolder(localEntry)
                            if (holder != null) {
                                VirtualSpaceDebugger.log("PROVIDER", "Routed in-process guest ContentProvider: $rawAuth -> ${localEntry.info.name}", hostContext)
                                return holder
                            }
                        }
                        if (VirtualMicroGClient.canBridgeProvider(guest.packageName, rawAuth)) {
                            val remoteHolder = VirtualMicroGClient.acquireRemoteProviderHolder(hostContext, guest, rawAuth)
                            if (remoteHolder != null) {
                                return remoteHolder
                            }
                        }
                        val isGmsSelf = guest.packageName == VirtualMicroGClient.PKG_GMS ||
                            VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_GMS)
                        if (!isGmsSelf && VirtualMicroGClient.isMicroGAuthority(rawAuth)) {
                            val key = "provider:$rawAuth"
                            val count = gmsIsolationCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                            if (count == 1 || count % 25 == 0) {
                                VirtualSpaceDebugger.warn("AMS", "Isolated GMS/GSF ContentProvider $rawAuth (count=$count)", hostContext)
                            }
                            return null
                        }
                    }
                }
                for (i in args.indices) {
                    val argStr = args[i] as? String
                    if (argStr != null && (argStr == guest.packageName || VirtualSpaceRuntime.companionPackages.containsKey(argStr))) {
                        args[i] = VirtualSpaceRuntime.hostPackageName
                    }
                }
                if (mName == "checkPermission" || mName == "checkPermissionWithToken") {
                    val perm = args.firstOrNull() as? String
                    if (perm != null && (perm in VM_AUTO_GRANTED_STORAGE_PERMS || perm in VM_AUTO_GRANTED_ACCOUNT_PERMS)) {
                        return PackageManager.PERMISSION_GRANTED
                    }
                }
                if (mName.startsWith("startActivity") && !mName.contains("IntentSender")) {
                    for (i in args.indices) {
                        val intent = args[i] as? Intent ?: continue
                        when (val decision = rewriteOutgoingActivityIntent(guest, intent, isPendingIntent = false, tag = "ATMS")) {
                            is ActivityIntentDecision.BlockSilently -> return 0 // ActivityManager.START_SUCCESS
                            is ActivityIntentDecision.Rewritten -> {
                                args[i] = decision.intent
                                // Clear resolvedType String right after Intent if rewritten to Stub/VirtualBrowser
                                if (args.getOrNull(i + 1) is String) {
                                    args[i + 1] = null
                                }
                            }
                            is ActivityIntentDecision.PassThrough -> Unit
                        }
                        break
                    }
                }
                // Milestone 21: Intercept plural startActivities(Intent[]) so multi-activity stacks cannot escape!
                if (mName.startsWith("startActivities")) {
                    rewriteIntentArrayInArgs(guest, args, isPendingIntent = false, tag = "ATMS_MULTI")
                }
                // Milestone 21-22: Intercept PendingIntent.getActivity / getActivities (IActivityManager.getIntentSender*)
                // in guest UI processes (:vp0..:vp3) so Chrome FirstRunActivity & notification PendingIntents
                // NEVER launch host browsers — while skipping :vgms / :vcX background service processes so :vgms
                // never binds a PendingIntent onto an unbootstrapped StubActivityP0!
                if (mName.startsWith("getIntentSender") &&
                    isPendingIntentRewriteAllowedForProcess(VirtualSpaceRuntime.currentProcessName)
                ) {
                    val senderType = (args.firstOrNull { it is Number } as? Number)?.toInt() ?: -1
                    if (isPendingIntentActivityType(senderType)) {
                        rewriteIntentArrayInArgs(guest, args, isPendingIntent = true, tag = "PENDING_INTENT")
                    }
                }
                if (mName.startsWith("registerReceiver") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Android 14-16 requires RECEIVER_EXPORTED (0x2) or RECEIVER_NOT_EXPORTED (0x4) on dynamic receivers.
                    // Legacy guest APKs targeting SDK <= 33 omit both flags -> inject RECEIVER_EXPORTED so receivers work!
                    val lastIntIdx = args.indices.lastOrNull { args[it] is Int }
                    if (lastIntIdx != null) {
                        val flags = args[lastIntIdx] as Int
                        if ((flags and 0x6) == 0) {
                            args[lastIntIdx] = flags or 0x2 // Context.RECEIVER_EXPORTED
                        }
                    }
                }
                if (mName.startsWith("broadcastIntent")) {
                    val intent = args.firstOrNull { it is Intent } as? Intent
                    if (intent != null && VirtualSpaceRuntime.dispatchLocalBroadcast(hostContext, intent)) {
                        return 0 // ActivityManager.BROADCAST_SUCCESS
                    }
                    if (intent != null && VirtualMicroGClient.canBridgeService(guest.packageName, intent)) {
                        VirtualMicroGClient.sendRemoteBroadcastAsync(hostContext, guest, intent)
                        return 0 // ActivityManager.BROADCAST_SUCCESS
                    }
                }
                if (mName == "startService" || mName == "startForegroundService" || mName.startsWith("bindService") || mName == "bindIsolatedService") {
                    val intent = args.firstOrNull { it is Intent } as? Intent
                    val comp = intent?.component
                    val targetPkg = comp?.packageName ?: intent?.`package`.orEmpty()
                    val action = intent?.action.orEmpty()
                    // v2.2: GMS's own chimney/telemetry plumbing is declared non-exported, so when we
                    // host GMS in our own process the real ActivityManager refuses the call and the
                    // SecurityException kills :vgms (taking every Google service with it). Answer it
                    // locally: there is no guest-visible behaviour behind these intents.
                    if (VirtualMicroGClient.isSelfOnlyGmsPlumbing(targetPkg, action)) {
                        val key = "$mName:$action:self-plumbing"
                        val count = gmsIsolationCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                        if (count == 1 || count % 25 == 0) {
                            VirtualSpaceDebugger.log(
                                "AMS",
                                "v2.2: absorbed $mName($targetPkg/$action) inside the VM (count=$count) " +
                                    "— non-exported GMS telemetry service would otherwise kill :vgms",
                                hostContext,
                            )
                        }
                        // v2.11: return the RIGHT TYPE. Returning the Int 1 here produced, once per
                        // GMS self-call:
                        //   ClassCastException: Couldn't convert result of type java.lang.Integer
                        //   to android.content.ComponentName
                        // which our Instrumentation wrapper turns into Instrumentation.onException and
                        // a fresh :vgms spawn — 12 crash-loop restarts between 12:19 and 12:22 in the
                        // 12:24 log, all of them caused by the very "fix" that was supposed to keep
                        // :vgms alive. Same trap as writeInterfaceToken: the type must match or the
                        // framework aborts the caller.
                        return swallowedServiceReturn(method.returnType, intent)
                    }
                    val localSvc = VirtualSpaceRuntime.resolveServiceInGuest(intent)
                    if (intent != null && localSvc != null) {
                        return if (mName == "startService" || mName == "startForegroundService") {
                            VirtualSpaceRuntime.startLocalService(hostContext, intent, localSvc)
                        } else {
                            val iSvcConnCls = VirtualSpaceReflect.findClass("android.app.IServiceConnection")
                            val svcConn = if (iSvcConnCls != null) {
                                args.firstOrNull { it != null && iSvcConnCls.isInstance(it) }
                            } else null
                            // Milestone 19: Chromium GPU/Renderer & isolated child Services MUST run
                            // in real separate OS processes (:vc0..:vc7) — never in-process inside :vpX!
                            if (!VirtualSpaceRuntime.isChildProcess(VirtualSpaceRuntime.currentProcessName) &&
                                (mName == "bindIsolatedService" ||
                                    VirtualChildProcessClient.requiresSeparateProcess(guest, localSvc))
                            ) {
                                VirtualChildProcessClient.bindChildService(hostContext, guest, localSvc, intent, svcConn)
                            } else {
                                VirtualSpaceRuntime.bindLocalService(hostContext, intent, localSvc, svcConn)
                            }
                        }
                    }
                    // Milestone 16: Bridge guest microG Services (com.google.android.gms) & microG Companion
                    // (com.android.vending / ILicensingService) calls straight into dedicated :vgms host!
                    if (intent != null && VirtualMicroGClient.canBridgeService(guest.packageName, intent)) {
                        return if (mName == "startService" || mName == "startForegroundService") {
                            VirtualMicroGClient.startRemoteServiceAsync(hostContext, guest, intent)
                        } else {
                            val iSvcConnCls = VirtualSpaceReflect.findClass("android.app.IServiceConnection")
                            val svcConn = if (iSvcConnCls != null) {
                                args.firstOrNull { it != null && iSvcConnCls.isInstance(it) }
                            } else null
                            VirtualMicroGClient.bindRemoteServiceAsync(hostContext, guest, intent, svcConn)
                        }
                    }
                    val isGmsSelf = guest.packageName == VirtualMicroGClient.PKG_GMS ||
                        guest.packageName == VirtualMicroGClient.PKG_VENDING ||
                        VirtualSpaceRuntime.companionPackages.isNotEmpty()
                    if (!isGmsSelf && VirtualMicroGClient.isMicroGTargetIntent(targetPkg, action)) {
                        val key = "$mName:$targetPkg:$action"
                        val count = gmsIsolationCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                        if (count == 1 || count == 10 || count % 50 == 0) {
                            VirtualSpaceDebugger.warn("AMS", "Isolated GMS/Play service call $mName(pkg=$targetPkg act=$action, count=$count)", hostContext)
                        }
                        return defaultReturnFor(method.returnType, null)
                    }
                    // Milestone 21: Block binding to host phone browsers' CustomTabsService (e.g. Opera Mini / host Chrome)
                    if (isCustomTabsServiceAction(action) && targetPkg != guest.packageName) {
                        VirtualSpaceDebugger.log("VBROWSER", "Blocked host CustomTabsService bind ($targetPkg) so login stays inside VirtualBrowserActivity", hostContext)
                        return defaultReturnFor(method.returnType, null)
                    }
                }
                if (mName == "unbindService") {
                    val conn = args.firstOrNull()
                    if (VirtualChildProcessClient.unbindChildService(hostContext, conn)) {
                        return true
                    }
                    if (VirtualSpaceRuntime.unbindLocalService(hostContext, conn)) {
                        return true
                    }
                }
                if (mName == "updateServiceGroup") {
                    val conn = args.firstOrNull()
                    if (VirtualChildProcessClient.isTrackedChildConnection(conn)) {
                        return null
                    }
                }
                if (mName == "stopService") {
                    val intent = args.firstOrNull { it is Intent } as? Intent
                    val localSvc = VirtualSpaceRuntime.resolveServiceInGuest(intent)
                    if (localSvc != null) {
                        VirtualSpaceRuntime.stopLocalService(hostContext, localSvc.name)
                        return 1
                    }
                }
                if (mName == "stopServiceToken") {
                    val token = args.firstOrNull { VirtualSpaceRuntime.isLocalServiceToken(it) }
                    if (token != null) {
                        VirtualSpaceRuntime.stopLocalServiceByToken(hostContext, token)
                        return true
                    }
                }
                if (mName == "setServiceForeground") {
                    val comp = args.firstOrNull { it is ComponentName } as? ComponentName
                    val token = args.firstOrNull { VirtualSpaceRuntime.isLocalServiceToken(it) }
                    if (token != null || comp?.packageName == guest.packageName) {
                        return null
                    }
                }
            }
            // Milestone 28: Chrome crash — unstableProviderDied(null) NPE when connection is null.
            // Never forward a null IContentProvider / connection to the real AMS.
            if (mName == "unstableProviderDied" && (args == null || args.isEmpty() || args[0] == null)) {
                VirtualSpaceDebugger.warn("AMS", "m28: swallowed unstableProviderDied(null) — Chrome provider race", hostContext)
                return null
            }
            return try {
                val res = if (args == null) method.invoke(base) else method.invoke(base, *args)
                if (res != null && mName.startsWith("getContentProvider")) {
                    wrapContentProviderHolder(res)
                }
                if (guest != null && mName == "getRunningAppProcesses" && res is List<*>) {
                    val myPid = Process.myPid()
                    val hostPkg = VirtualSpaceRuntime.hostPackageName
                    val hostUid = VirtualSpaceRuntime.hostUid
                    val isVgmsHost = VirtualSpaceRuntime.companionPackages.isNotEmpty()
                    val guestProc = guest.applicationInfo.processName?.takeIf { it.isNotBlank() } ?: guest.packageName
                    for (item in res) {
                        if (item !is android.app.ActivityManager.RunningAppProcessInfo) continue
                        if (item.pid == myPid) {
                            item.processName = guestProc
                            item.pkgList = arrayOf(guest.packageName)
                        } else if (isVgmsHost) {
                            // Milestone 18: microG's PackageUtils.getAndCheckPackage() calls
                            // packageFromProcessId(ctx, callingPid) -> getRunningAppProcesses() FIRST!
                            // Rewrite :vpX entries to their real guest packageName (or a multi-package
                            // list if unmapped) so PackageUtils NEVER returns "com.paradox.vm" and
                            // throws SecurityException on AdRequestService / GamesConnectService / etc.!
                            val mappedCaller = VirtualSpaceRuntime.bridgeCallerPidToPkg[item.pid]
                            val itemPkgs = item.pkgList
                            if (!mappedCaller.isNullOrBlank()) {
                                item.processName = mappedCaller
                                item.pkgList = arrayOf(mappedCaller)
                            } else if (item.uid == hostUid &&
                                (item.processName.orEmpty().startsWith("$hostPkg:") ||
                                    (itemPkgs != null && itemPkgs.size == 1 && itemPkgs[0] == hostPkg))
                            ) {
                                val fallbackPkgs = LinkedHashSet<String>().apply {
                                    addAll(VirtualSpaceRuntime.bridgeCallerPidToPkg.values)
                                    addAll(VirtualSpaceRuntime.externalPackageInfos.keys)
                                    addAll(VirtualSpaceRuntime.companionPackages.keys)
                                    add(VirtualMicroGClient.PKG_GMS)
                                    add(VirtualMicroGClient.PKG_VENDING)
                                    add(hostPkg)
                                }
                                item.pkgList = fallbackPkgs.toTypedArray()
                            }
                        }
                    }
                }
                res
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                val target = ite.targetException ?: ite
                if (target is SecurityException && (mName.contains("Provider") || mName.contains("Receiver") || mName.contains("Broadcast") || mName.contains("Service"))) {
                    VirtualSpaceDebugger.warn("AMS", "Recovered SecurityException in $mName: ${target.message}", hostContext)
                    return defaultReturnFor(method.returnType, null)
                }
                throw target
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. IPackageManager Proxy
    // -------------------------------------------------------------------------
    @SuppressLint("PrivateApi")
    private fun hookPackageManager(context: Context): Boolean {
        val atClass = Class.forName("android.app.ActivityThread")
        val origPm = VirtualSpaceReflect.getStaticField(atClass, "sPackageManager") ?: return false
        val iface = Class.forName("android.content.pm.IPackageManager")
        val proxy = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            PmInvocationHandler(context.applicationContext, origPm),
        )
        proxiedPackageManager = proxy
        VirtualSpaceReflect.setStaticField(atClass, "sPackageManager", proxy)
        runCatching {
            val appPm = context.packageManager
            VirtualSpaceReflect.setField(appPm, "mPM", proxy)
        }
        // Milestone 18: Disable Android 14-16 in-process PropertyInvalidatedCache for
        // PackageManager.getPackagesForUid() so microG (:vgms) ALWAYS calls our hooked
        // IPackageManager instead of reading a stale cached ["com.paradox.vm"]!
        listOf(
            "android.content.pm.PackageManager",
            "android.app.ApplicationPackageManager",
        ).forEach { clsName ->
            runCatching {
                val cls = Class.forName(clsName)
                listOf("disableGetPackagesForUidCache", "disableApplicationInfoCache", "disablePackageInfoCache").forEach { mName ->
                    val m = VirtualSpaceReflect.findMethod(cls, mName)
                    if (m != null) VirtualSpaceReflect.invoke(null, m)
                }
            }
        }
        return true
    }

    private class PmInvocationHandler(
        private val hostContext: Context,
        private val base: Any,
    ) : InvocationHandler {
        override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
            val guest = VirtualSpaceRuntime.activeGuest
            if (guest != null && args != null) {
                when (method.name) {
                    "getPackageInfo", "getPackageInfoVersioned" -> {
                        val reqPkg = args.firstOrNull()?.let { arg ->
                            when (arg) {
                                is String -> arg
                                else -> VirtualSpaceReflect.getField(arg, "mPackageName") as? String
                            }
                        }
                        if (reqPkg != null) {
                            if (reqPkg == guest.packageName) return guest.packageInfo
                            VirtualSpaceRuntime.companionPackages[reqPkg]?.let { return it.packageInfo }
                            VirtualSpaceRuntime.externalPackageInfos[reqPkg]?.let { pi ->
                                if (reqPkg == VirtualMicroGClient.PKG_GMS ||
                                    reqPkg == VirtualMicroGClient.PKG_GSF ||
                                    reqPkg == VirtualMicroGClient.PKG_VENDING
                                ) {
                                    // Ensure spoof sticks even if something reset versionCode
                                    if (pi.versionCode != VirtualSpaceRuntime.VM_SPOOFED_GMS_VERSION_CODE &&
                                        reqPkg == VirtualMicroGClient.PKG_GMS
                                    ) {
                                        pi.versionCode = VirtualSpaceRuntime.VM_SPOOFED_GMS_VERSION_CODE
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                            pi.longVersionCode = VirtualSpaceRuntime.VM_SPOOFED_GMS_VERSION_CODE.toLong()
                                        }
                                        pi.versionName = VirtualSpaceRuntime.VM_SPOOFED_GMS_VERSION_NAME
                                    }
                                    VirtualSpaceDebugger.log(
                                        "GMS_SPOOF",
                                        "getPackageInfo($reqPkg) -> versionCode=${pi.versionCode} name=${pi.versionName}",
                                        hostContext,
                                    )
                                }
                                return pi
                            }
                        }
                    }
                    "getApplicationInfo" -> {
                        val reqPkg = args.firstOrNull() as? String
                        if (reqPkg != null) {
                            if (reqPkg == guest.packageName) return guest.applicationInfo
                            VirtualSpaceRuntime.companionPackages[reqPkg]?.let { return it.applicationInfo }
                            VirtualSpaceRuntime.externalPackageInfos[reqPkg]?.applicationInfo?.let { return it }
                        }
                    }
                    "getActivityInfo" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        if (comp != null) {
                            val resolvedTarget = VirtualSpaceRuntime.resolveGuestActivityAlias(comp.className)
                            if (comp.packageName == guest.packageName || comp.className in guest.activities || resolvedTarget != null) {
                                val found = guest.activities[comp.className]
                                    ?: resolvedTarget?.let { t ->
                                        guest.activities[t]?.let { baseAi ->
                                            ActivityInfo(baseAi).apply {
                                                name = comp.className
                                                targetActivity = t
                                                packageName = guest.packageName
                                                applicationInfo = guest.applicationInfo
                                                processName = guest.applicationInfo.processName
                                            }
                                        }
                                    }
                                    ?: guest.activities.values.firstOrNull()
                                if (found != null) return found
                            }
                            VirtualSpaceRuntime.companionPackages[comp.packageName]?.activities?.get(comp.className)?.let { return it }
                        }
                    }
                    "getServiceInfo" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        if (comp != null) {
                            if (comp.className in guest.services) return guest.services[comp.className]
                            VirtualSpaceRuntime.companionPackages[comp.packageName]?.services?.get(comp.className)?.let { return it }
                        }
                    }
                    "getReceiverInfo" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        if (comp != null) {
                            if (comp.className in guest.receivers) return guest.receivers[comp.className]
                            VirtualSpaceRuntime.companionPackages[comp.packageName]?.receivers?.get(comp.className)?.let { return it }
                        }
                    }
                    "getProviderInfo" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        if (comp != null) {
                            if (comp.packageName == guest.packageName) {
                                guest.providers.firstOrNull { it.name == comp.className }?.let { return it }
                            }
                            VirtualSpaceRuntime.companionPackages[comp.packageName]?.providers
                                ?.firstOrNull { it.name == comp.className }?.let { return it }
                        }
                    }
                    "resolveContentProvider" -> {
                        val auth = args.firstOrNull() as? String
                        val found = VirtualSpaceRuntime.findLocalProviderInfo(auth)
                        if (found != null) return found
                    }
                    "getPackageUid", "getPackageUidAsUser" -> {
                        val reqPkg = args.firstOrNull() as? String
                        // v2.6: this used to answer with the HOST uid for every package the VM
                        // emulates — and that is precisely what broke the host account bridge.
                        //
                        // AccountManagerService filters accounts by "is the caller the same uid as,
                        // or sharing a uid with, the authenticator package". Answering
                        // getPackageUid("com.google.android.gms") == our own uid inside a guest
                        // process made AMS believe com.google and com.paradox.vm share a uid, so it
                        // threw the caller out of its own account list. Effect, measured on device
                        // 2026-12-03 05:13 and again 09:45: the Google Back-end screen, running in
                        // :main, showed "0 google accounts; all visible accounts = none" every time a
                        // VM guest was alive — Gmail, Kimi, anything — while permission showed granted.
                        //
                        // The impersonation is still needed by GMS/GSF/Vending companions (they check
                        // their own uid while hosted); it is NOT needed for the host UI reading its own
                        // accounts, so it is scoped to the companion and guest's own package only, and
                        // never claimed for a package the host legitimately shares no uid with.
                        val isCompanion = reqPkg != null && VirtualSpaceRuntime.companionPackages.containsKey(reqPkg)
                        if (reqPkg != null && (isCompanion || reqPkg == guest.packageName)) {
                            return VirtualSpaceRuntime.hostUid
                        }
                    }
                    "getPackagesForUid" -> {
                        val uid = (args.firstOrNull() as? Number)?.toInt()
                        if (uid == VirtualSpaceRuntime.hostUid) {
                            if (VirtualSpaceRuntime.companionPackages.isNotEmpty()) {
                                val pkgs = LinkedHashSet<String>()
                                VirtualSpaceRuntime.lastBridgeCallerPkg.takeIf { it.isNotBlank() }?.let { pkgs += it }
                                pkgs.addAll(VirtualSpaceRuntime.bridgeCallerPidToPkg.values)
                                pkgs.addAll(VirtualSpaceRuntime.externalPackageInfos.keys)
                                pkgs.addAll(VirtualSpaceRuntime.companionPackages.keys)
                                pkgs += VirtualMicroGClient.PKG_GSF
                                return pkgs.toTypedArray()
                            }
                            return arrayOf(guest.packageName)
                        }
                    }
                    "getNameForUid" -> {
                        val uid = (args.firstOrNull() as? Number)?.toInt()
                        if (uid == VirtualSpaceRuntime.hostUid) {
                            if (VirtualSpaceRuntime.companionPackages.isNotEmpty() && VirtualSpaceRuntime.lastBridgeCallerPkg.isNotBlank()) {
                                return VirtualSpaceRuntime.lastBridgeCallerPkg
                            }
                            return guest.packageName
                        }
                    }
                    "checkPermission", "checkUidPermission" -> {
                        val perm = args.firstOrNull() as? String
                        if (perm != null && (perm in VM_AUTO_GRANTED_STORAGE_PERMS || perm in VM_AUTO_GRANTED_ACCOUNT_PERMS)) {
                            return PackageManager.PERMISSION_GRANTED
                        }
                        if (args.size >= 2) {
                            val p = args[1] as? String
                            if (p != null && (p == guest.packageName || VirtualSpaceRuntime.companionPackages.containsKey(p))) {
                                args[1] = VirtualSpaceRuntime.hostPackageName
                            }
                        }
                    }
                    "getInstallerPackageName" -> {
                        val reqPkg = args.firstOrNull() as? String
                        if (reqPkg == guest.packageName || VirtualSpaceRuntime.externalPackageInfos.containsKey(reqPkg)) {
                            return "com.android.vending"
                        }
                    }
                    "getInstallSourceInfo" -> {
                        val reqPkg = args.firstOrNull() as? String
                        if ((reqPkg == guest.packageName || VirtualSpaceRuntime.externalPackageInfos.containsKey(reqPkg)) &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ) {
                            val info = buildPlayStoreInstallSourceInfo()
                            if (info != null) return info
                        }
                    }
                    "setComponentEnabledSetting" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        val newState = (args.getOrNull(1) as? Number)?.toInt()
                        if (comp != null && (comp.packageName == guest.packageName || VirtualSpaceRuntime.companionPackages.containsKey(comp.packageName)) && newState != null) {
                            guestComponentStates["${comp.packageName}/${comp.className}"] = newState
                            return null
                        }
                    }
                    "getComponentEnabledSetting" -> {
                        val comp = args.firstOrNull() as? ComponentName
                        if (comp != null && (comp.packageName == guest.packageName || VirtualSpaceRuntime.companionPackages.containsKey(comp.packageName))) {
                            return guestComponentStates["${comp.packageName}/${comp.className}"]
                                ?: PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        }
                    }
                    "resolveIntent" -> {
                        val intent = args.firstOrNull() as? Intent
                        val targetAi = VirtualSpaceRuntime.resolveActivityInGuest(intent)
                        if (targetAi != null) {
                            return ResolveInfo().apply {
                                activityInfo = targetAi
                                isDefault = true
                                match = 0x200000
                            }
                        }
                        if (intent != null && shouldIntentUseVirtualBrowser(guest, intent)) {
                            return buildVirtualBrowserResolveInfo(hostContext)
                        }
                    }
                    "queryIntentActivities", "queryIntentActivityOptions" -> {
                        val intent = args.firstOrNull { it is Intent } as? Intent
                        val targetAi = VirtualSpaceRuntime.resolveActivityInGuest(intent)
                        if (targetAi != null) {
                            val ri = ResolveInfo().apply {
                                activityInfo = targetAi
                                isDefault = true
                                match = 0x200000
                            }
                            wrapResolveInfoList(method.returnType, listOf(ri))?.let { return it }
                        }
                        if (intent != null && shouldIntentUseVirtualBrowser(guest, intent)) {
                            wrapResolveInfoList(method.returnType, listOf(buildVirtualBrowserResolveInfo(hostContext)))?.let { return it }
                        }
                        // Passthrough fallback: strip host phone clone of guest.packageName (and host browsers
                        // for any http/https query) so guest apps never discover host Chrome / host Opera Mini!
                        val rawResult = try {
                            method.invoke(base, *args)
                        } catch (ite: java.lang.reflect.InvocationTargetException) {
                            val target = ite.targetException ?: ite
                            if (target is SecurityException) {
                                VirtualSpaceDebugger.warn("PM", "Recovered SecurityException in ${method.name}: ${target.message}", hostContext)
                                return defaultReturnFor(method.returnType, null)
                            }
                            throw target
                        }
                        return filterHostClonesFromResolveList(rawResult, method.returnType, guest, intent)
                    }
                    "resolveService" -> {
                        val intent = args.firstOrNull() as? Intent
                        val targetSi = VirtualSpaceRuntime.resolveServiceInGuest(intent)
                            ?: if (intent != null && VirtualMicroGClient.canBridgeService(guest.packageName, intent)) {
                                VirtualMicroGClient.resolveRemoteServiceInfo(hostContext, guest, intent)
                            } else null
                        if (targetSi != null) {
                            return ResolveInfo().apply { serviceInfo = targetSi }
                        }
                        if (isCustomTabsServiceAction(intent?.action)) {
                            return null
                        }
                    }
                    "queryIntentServices" -> {
                        val intent = args.firstOrNull() as? Intent
                        val targetSi = VirtualSpaceRuntime.resolveServiceInGuest(intent)
                            ?: if (intent != null && VirtualMicroGClient.canBridgeService(guest.packageName, intent)) {
                                VirtualMicroGClient.resolveRemoteServiceInfo(hostContext, guest, intent)
                            } else null
                        if (targetSi != null) {
                            val ri = ResolveInfo().apply { serviceInfo = targetSi }
                            wrapResolveInfoList(method.returnType, listOf(ri))?.let { return it }
                        }
                        // Milestone 21: Hide host phone browsers' CustomTabsService (Opera Mini / host Chrome)
                        // so guest OAuth SDKs cleanly use ACTION_VIEW -> VirtualBrowserActivity!
                        if (isCustomTabsServiceAction(intent?.action)) {
                            wrapResolveInfoList(method.returnType, emptyList())?.let { return it }
                        }
                    }
                }
            }
            return try {
                if (args == null) method.invoke(base) else method.invoke(base, *args)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                val target = ite.targetException ?: ite
                if (target is SecurityException) {
                    VirtualSpaceDebugger.warn("PM", "Recovered SecurityException in ${method.name}: ${target.message}", hostContext)
                    return if (method.name == "checkPermission") PackageManager.PERMISSION_DENIED else defaultReturnFor(method.returnType, null)
                }
                throw target
            }
        }

        private fun shouldIntentUseVirtualBrowser(
            guest: VirtualSpaceRuntime.LoadedGuestApp,
            intent: Intent,
        ): Boolean {
            val act = intent.action
            val scheme = intent.data?.scheme?.lowercase()
            val targetPkg = intent.component?.packageName ?: intent.`package`
            val hasCustomTabs = runCatching { intent.hasExtra(EXTRA_CUSTOM_TABS_SESSION) }.getOrDefault(false)
            val guestIsBrowser = isGuestBrowserApp(guest.packageName, VirtualSpaceRuntime.activeGuestActionIndex)
            return shouldRouteToVirtualBrowser(act, scheme, targetPkg, hasCustomTabs, guest.packageName, guestIsBrowser)
        }

        private fun buildVirtualBrowserResolveInfo(context: Context): ResolveInfo {
            val hostPkg = VirtualSpaceRuntime.hostPackageName.ifBlank { context.packageName }
            val baseAi = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getActivityInfo(
                    ComponentName(hostPkg, VirtualBrowserActivity::class.java.name),
                    0,
                )
            }.getOrNull()
            val ai = if (baseAi != null) {
                ActivityInfo(baseAi).apply {
                    exported = true
                    enabled = true
                }
            } else {
                ActivityInfo().apply {
                    packageName = hostPkg
                    name = VirtualBrowserActivity::class.java.name
                    applicationInfo = context.applicationInfo
                    exported = true
                    enabled = true
                }
            }
            return ResolveInfo().apply {
                activityInfo = ai
                isDefault = true
                priority = 0
                preferredOrder = 0
                match = 0x200000 // IntentFilter.MATCH_CATEGORY_SCHEME
            }
        }

        private fun wrapResolveInfoList(returnType: Class<*>, items: List<ResolveInfo>): Any? {
            if (returnType.name == "android.content.pm.ParceledListSlice") {
                return runCatching {
                    val ctor = returnType.getConstructor(List::class.java)
                    ctor.newInstance(items)
                }.getOrNull()
            }
            if (List::class.java.isAssignableFrom(returnType)) {
                return items
            }
            return null
        }

        private fun filterHostClonesFromResolveList(
            rawResult: Any?,
            returnType: Class<*>,
            guest: VirtualSpaceRuntime.LoadedGuestApp,
            intent: Intent?,
        ): Any? {
            if (rawResult == null) return null
            val rawList: List<*> = when {
                rawResult is List<*> -> rawResult
                rawResult.javaClass.name == "android.content.pm.ParceledListSlice" -> {
                    val mGet = VirtualSpaceReflect.findMethod(rawResult.javaClass, "getList")
                    (if (mGet != null) VirtualSpaceReflect.invoke(rawResult, mGet) as? List<*> else null)
                        ?: return rawResult
                }
                else -> return rawResult
            }
            val scheme = intent?.data?.scheme?.lowercase().orEmpty()
            val isWebQuery = scheme == "http" || scheme == "https"
            var changed = false
            val filtered = ArrayList<ResolveInfo>(rawList.size)
            for (elem in rawList) {
                val ri = elem as? ResolveInfo ?: continue
                val pkg = ri.activityInfo?.packageName.orEmpty()
                if (pkg == guest.packageName) {
                    // Replace host copy of guest package with the VM guest's own ActivityInfo!
                    val normClass = ri.activityInfo?.name.orEmpty()
                    val vmAi = guest.activities[normClass]
                        ?: VirtualSpaceRuntime.resolveGuestActivityAlias(normClass)?.let { guest.activities[it] }
                        ?: guest.activities[guest.launcherActivity]
                    if (vmAi != null) {
                        filtered += ResolveInfo(ri).apply { activityInfo = vmAi }
                    }
                    changed = true
                    continue
                }
                if (isWebQuery && pkg in KNOWN_BROWSER_PACKAGES) {
                    changed = true
                    continue
                }
                filtered += ri
            }
            if (!changed) return rawResult
            if (isWebQuery && filtered.isEmpty()) {
                filtered += buildVirtualBrowserResolveInfo(hostContext)
            }
            return wrapResolveInfoList(returnType, filtered) ?: rawResult
        }
    }

    // -------------------------------------------------------------------------
    // 5. Global ServiceManager.sCache Binder Proxy + System Service UID Sanitizers
    // -------------------------------------------------------------------------
    @SuppressLint("PrivateApi")
    private fun hookServiceManagerBinder(
        serviceName: String,
        ifaceName: String,
        swallowSecEx: Boolean,
    ): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.ServiceManager") ?: return false
        val getService = VirtualSpaceReflect.findMethod(smClass, "getService", String::class.java) ?: return false
        val rawBinder = VirtualSpaceReflect.invoke(null, getService, serviceName) as? IBinder ?: return false
        val stubClass = VirtualSpaceReflect.findClass("$ifaceName\$Stub") ?: return false
        val asInterface = VirtualSpaceReflect.findMethod(stubClass, "asInterface", IBinder::class.java) ?: return false
        val origIface = VirtualSpaceReflect.invoke(null, asInterface, rawBinder) ?: return false
        val iface = VirtualSpaceReflect.findClass(ifaceName) ?: return false
        val proxyIface = createPkgSanitizingProxy(iface, origIface, serviceName, swallowSecEx) as? IInterface ?: return false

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
        val sCache = VirtualSpaceReflect.getStaticField(smClass, "sCache") as? MutableMap<String, IBinder> ?: return false
        sCache[serviceName] = proxyBinder
        return true
    }

    /**
     * Milestone 26: Pure JVM-testable classifier — true when an outgoing guest Activity intent
     * targets a VM-installed microG UI class (`org.microg.*`, e.g. ConsentSignInActivity or
     * LoginActivity) that can never resolve inside the active guest nor on the host, and therefore
     * must be wrapped into a cross-guest slot stub instead of escaping.
     */
    internal fun isCrossGuestMicroGUiIntent(
        targetPkg: String?,
        componentClass: String?,
        microGInstalled: Boolean,
    ): Boolean {
        if (!microGInstalled) return false
        val pkg = targetPkg.orEmpty()
        val comp = componentClass.orEmpty()
        // Consent / login UIs from microG package
        if ((pkg == VirtualMicroGClient.PKG_GMS || pkg == VirtualMicroGClient.PKG_VENDING) &&
            comp.startsWith("org.microg.")
        ) {
            return true
        }
        // GoogleApiActivity may be declared under the GUEST package (play-services-basement
        // manifest merge) or under com.google.android.gms — both need stub handling.
        if (comp.contains("GoogleApiActivity")) return true
        return false
    }

    /**
     * Milestone 26: Cheap availability probe for VM-installed microG usable from ANY Paradox VM
     * process (:vgms, :vpX). Covers the bridge flags set by VirtualMicroGClient.initForGuestProcess
     * plus the companion/external package registries populated during guest preload.
     */
    private fun microGUiInstalledFor(hostContext: Context): Boolean {
        if (VirtualMicroGClient.isAvailableForTarget(VirtualMicroGClient.PKG_GMS) ||
            VirtualMicroGClient.isAvailableForTarget(VirtualMicroGClient.PKG_VENDING)
        ) {
            return true
        }
        return VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_GMS) ||
            VirtualSpaceRuntime.companionPackages.containsKey(VirtualMicroGClient.PKG_VENDING) ||
            VirtualSpaceRuntime.externalPackageInfos.containsKey(VirtualMicroGClient.PKG_GMS) ||
            VirtualSpaceRuntime.externalPackageInfos.containsKey(VirtualMicroGClient.PKG_VENDING) ||
            runCatching {
                File(hostContext.filesDir, "vms").isDirectory &&
                    File(hostContext.filesDir, "vms").listFiles()?.any { vmDir ->
                        File(vmDir, "rootfs/data/app/${VirtualMicroGClient.PKG_GMS}/base.apk").isFile
                    } == true
            }.getOrDefault(false)
    }

    /**
     * Milestone 27: Pure JVM-testable classifier — true when a stub launch must stay UNWRAPPED
     * because the hosting slot cannot load the target class:
     * 1. The stub carries EXTRA_STUB_TARGET_GUEST_PKG naming a DIFFERENT VM guest (m26 rule), or
     * 2. no extra but the target component package is a different guest whose class is missing
     *    from the hosting guest's activity map (the 09:49:23 ConsentSignInActivity
     *    ClassNotFoundException that crashed Takashi before the recovery existed!).
     */
    internal fun keepCrossGuestStubIntact(
        extraGuestPkg: String?,
        hostGuestPkg: String?,
        targetCompPkg: String,
        targetClass: String,
        hostGuestHasClass: Boolean,
    ): Boolean {
        // Milestone 31: ConsentSignIn / GoogleApiActivity on a NON-microG guest must stay
        // as a stub so BaseStubActivity can instant-OK them.
        // - GoogleApiActivity is merged into many game manifests (play-services-basement);
        //   without this, unwrap loads the real activity → "Update Google Play services".
        // - When the active guest IS microG itself, fall through so the real consent UI
        //   can load from microG's ClassLoader (unit test case 3).
        val isConsentOrApiNag = targetClass.contains("ConsentSignInActivity") ||
            targetClass.contains("consent.Consent") ||
            targetClass.contains("GoogleApiActivity")
        val isMicroGHost = hostGuestPkg == VirtualMicroGClient.PKG_GMS ||
            hostGuestPkg == VirtualMicroGClient.PKG_VENDING ||
            hostGuestPkg == "com.google.android.gsf"
        // Only force keep-intact when a real non-microG guest is hosting the slot.
        // hostGuestPkg == null (empty slot) falls through to legacy recovery (test case 4).
        if (isConsentOrApiNag && hostGuestPkg != null && !isMicroGHost) {
            return true
        }
        if (!extraGuestPkg.isNullOrBlank()) {
            return hostGuestPkg == null || hostGuestPkg != extraGuestPkg
        }
        val guestPkg = hostGuestPkg ?: return false
        if (targetCompPkg.isBlank() || targetClass.isBlank()) return false
        if (targetCompPkg == guestPkg) return false
        return !hostGuestHasClass
    }

    /**
     * Pure JVM-testable guard: detects host Android & host Google Play Services account-picker
     * Activities that would expose the host phone's Gmail accounts into a guest VM app.
     */
    internal fun isBlockedHostAccountPickerIntent(
        action: String?,
        componentClass: String?,
        targetPkg: String?,
        guestPkg: String,
    ): Boolean {
        val act = action.orEmpty()
        val comp = componentClass.orEmpty()
        val pkg = targetPkg.orEmpty()
        // Milestone 25: Intents explicitly targeting the guest's OWN package are in-guest Activities
        // (resolved later by resolveActivityInGuest) — NEVER host pickers. This generalizes the
        // Milestone 17 SignInHubActivity exception to VM-installed Settings/GMS/GSF/Vending clones.
        if (pkg.isNotBlank() && pkg == guestPkg) {
            return false
        }
        if (act == "android.accounts.action.CHOOSE_ACCOUNT" ||
            act == "com.google.android.gms.common.account.CHOOSE_ACCOUNT" ||
            act == "com.google.android.gms.auth.GOOGLE_SIGN_IN" ||
            comp == "android.accounts.ChooseTypeAndAccountActivity" ||
            comp == "android.accounts.ChooseAccountActivity"
        ) {
            return true
        }
        // Milestone 25: Guest "Add account" buttons commonly fire host Settings account intents
        // (Settings.ACTION_ADD_ACCOUNT_SETTINGS / ACTION_SYNC_SETTINGS / ACTION_ACCOUNT_SYNC_SETTINGS)
        // which open the REAL phone's Gmail account list inside the VM. They MUST land in
        // VirtualAccountPickerActivity instead of escaping to the host!
        if (act == "android.settings.ADD_ACCOUNT_SETTINGS" ||
            act == "android.settings.SYNC_SETTINGS" ||
            act == "android.settings.ACCOUNT_SYNC_SETTINGS"
        ) {
            return true
        }
        // Never block microG Services' own internal Activities when microG Services is the foreground guest
        if (guestPkg == VirtualMicroGClient.PKG_GMS || guestPkg == VirtualMicroGClient.PKG_GSF) return false
        // Milestone 25: Explicit host Settings account Activities (com.android.settings.accounts.
        // AddAccountSettings / ChooseTypeAndAccountActivity / ManageAccountsActivity / AccountSyncSettings)
        if (pkg == "com.android.settings" &&
            (comp.contains("account", ignoreCase = true) || comp.contains("sync", ignoreCase = true))
        ) {
            return true
        }
        // Milestone 25: Host GMS auth/account/sign-in UI beyond the four previously-covered prefixes —
        // e.g. com.google.android.gms.common.AccountPickerActivity (AccountPicker.getAccountPickerIntent),
        // com.google.android.gms.auth.AccountSignInActivity, and any uiflow/sign-in variants.
        if (pkg == VirtualMicroGClient.PKG_GMS || (pkg != guestPkg && comp.startsWith("com.google.android.gms."))) {
            if (comp.startsWith("com.google.android.gms.auth.") ||
                comp.startsWith("com.google.android.gms.signin.") ||
                comp.startsWith("com.google.android.gms.common.account.") ||
                comp.contains("account", ignoreCase = true) ||
                comp.contains("signin", ignoreCase = true) ||
                comp.contains("uiflow", ignoreCase = true)
            ) {
                return true
            }
        }
        // Milestone 25: Host Google Services Framework login (com.google.android.gsf.login.LoginActivity)
        if (pkg == VirtualMicroGClient.PKG_GSF &&
            (comp.contains("login", ignoreCase = true) ||
                comp.contains("account", ignoreCase = true) ||
                comp.contains("auth", ignoreCase = true))
        ) {
            return true
        }
        // Milestone 25: Host Play Store sign-in (com.android.vending.SignInActivity)
        if (pkg == VirtualMicroGClient.PKG_VENDING &&
            (comp.contains("signin", ignoreCase = true) ||
                comp.contains("account", ignoreCase = true) ||
                comp.contains("auth", ignoreCase = true))
        ) {
            return true
        }
        return false
    }

    /**
     * Milestone 16-17: Isolates Android 14-16 CredentialManager (`ICredentialManager`) so apps like
     * Qwen Studio, Claude, and DeepSeek NEVER see host phone Gmail accounts, AND fulfills
     * `TYPE_GOOGLE_ID_TOKEN_CREDENTIAL` requests directly via VM microG (`:vgms`) when the user
     * has signed into a VM Google account!
     */
    @SuppressLint("PrivateApi")
    private fun hookCredentialManager(context: Context): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.ServiceManager") ?: return false
        val getService = VirtualSpaceReflect.findMethod(smClass, "getService", String::class.java) ?: return false
        val rawBinder = VirtualSpaceReflect.invoke(null, getService, "credential") as? IBinder ?: return false
        val iface = VirtualSpaceReflect.findClass("android.credentials.ICredentialManager") ?: return false
        val stubClass = VirtualSpaceReflect.findClass("android.credentials.ICredentialManager\$Stub") ?: return false
        val asInterface = VirtualSpaceReflect.findMethod(stubClass, "asInterface", IBinder::class.java) ?: return false
        val origIface = VirtualSpaceReflect.invoke(null, asInterface, rawBinder) ?: return false

        val appCtx = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val proxyIface = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    val mName = method.name
                    if (mName == "asBinder") return rawBinder
                    if (mName == "executeGetCredential" || mName == "executePrepareGetCredential" ||
                        mName == "executeCreateCredential" || mName == "clearCredentialState" ||
                        mName == "getCredential" || mName == "createCredential"
                    ) {
                        val guest = VirtualSpaceRuntime.activeGuest
                        val guestPkg = guest?.packageName ?: "guest"
                        val errType = when {
                            mName.contains("Create") -> "android.credentials.CreateCredentialException.TYPE_NO_CREATE_OPTIONS"
                            mName.contains("Clear") -> "android.credentials.ClearCredentialStateException.TYPE_UNKNOWN"
                            else -> "android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL"
                        }

                        // Milestone 17: For executeGetCredential / getCredential with a Google ID
                        // Token option (DeepSeek, Qwen Studio, etc.), fulfill directly using the
                        // VM's isolated Google account via :vgms microG!
                        if ((mName == "executeGetCredential" || mName == "getCredential") &&
                            guest != null &&
                            args != null &&
                            VirtualMicroGClient.isAvailableForTarget(VirtualMicroGClient.PKG_GMS)
                        ) {
                            val googleOpt = extractGoogleIdCredentialRequest(args)
                            val callbackArg = args.firstOrNull { arg ->
                                arg != null && VirtualSpaceReflect.findMethod(
                                    arg.javaClass,
                                    "onError",
                                    String::class.java,
                                    String::class.java,
                                ) != null
                            }
                            // v2.9 (integrated from the parallel fix): the VM's virtual store is
                            // often legitimately empty — a fresh VM has no accounts until something
                            // signs in. Requiring it here meant every "Continue with Google" credential
                            // request fell through to "Blocked host CredentialManager" +
                            // TYPE_NO_CREDENTIAL, which is the loop in Kimi at 11:05:52 (x3).
                            //
                            // The account to use is now: a VM account if one exists, else the account
                            // this user pinned through the system picker, else a probed phone account
                            // when the bridge is on. All read-only on the phone.
                            val vmGoogleAccounts = VirtualAccountManager.getAccounts("com.google")
                            val pinnedOrProbed = if (vmGoogleAccounts.isEmpty() && HostAccountBridge.isEnabled(appCtx)) {
                                val pinned = HostAccountBridge.getPinnedAccount(appCtx)
                                if (pinned != null) listOf(Account(pinned, "com.google"))
                                else HostAccountBridge.probe(appCtx).accounts.map { Account(it, "com.google") }
                            } else {
                                emptyList()
                            }
                            if (googleOpt != null && callbackArg != null &&
                                (vmGoogleAccounts.isNotEmpty() || pinnedOrProbed.isNotEmpty())
                            ) {
                                val targetAccount = vmGoogleAccounts.firstOrNull() ?: pinnedOrProbed.first()
                                VirtualSpaceDebugger.log(
                                    "CREDENTIAL",
                                    "Fulfilling CredentialManager.$mName for $guestPkg via VM microG (${targetAccount.name}, clientId=${googleOpt.serverClientId.take(24)}...)",
                                    appCtx,
                                )
                                VirtualMicroGClient.performGoogleSignInAsync(
                                    hostContext = appCtx,
                                    vmId = guest.vmId,
                                    callerPkg = guest.packageName,
                                    callerApk = guest.apkPath,
                                    account = targetAccount,
                                    serverClientId = googleOpt.serverClientId,
                                    scopesCsv = "openid email profile",
                                    requestIdToken = true,
                                    requestServerAuthCode = false,
                                    forceRefreshToken = false,
                                    nonce = googleOpt.nonce,
                                ) { res ->
                                    val builtResponse = if (res.success && res.idToken.isNotBlank()) {
                                        buildAndroidGetCredentialResponse(guest.classLoader, googleOpt.optionType, res)
                                    } else null
                                    mainHandler.post {
                                        if (builtResponse != null) {
                                            val onResp = callbackArg.javaClass.methods.firstOrNull {
                                                it.name == "onResponse" && it.parameterTypes.size == 1
                                            }
                                            if (onResp != null) {
                                                runCatching {
                                                    onResp.invoke(callbackArg, builtResponse)
                                                    VirtualSpaceDebugger.log(
                                                        "CREDENTIAL",
                                                        "Delivered VM microG Google ID Token credential to $guestPkg (${res.email})",
                                                        appCtx,
                                                    )
                                                }.onFailure { err ->
                                                    val root = VirtualSpaceDebugger.rootCause(err)
                                                    VirtualSpaceDebugger.warn("CREDENTIAL", "onResponse failed: ${root.javaClass.simpleName}: ${root.message}", appCtx)
                                                    deliverCredentialError(callbackArg, errType, "Credential delivery failed")
                                                }
                                                return@post
                                            }
                                        }
                                        VirtualSpaceDebugger.warn(
                                            "CREDENTIAL",
                                            "VM microG ID token minting returned empty for $guestPkg (${res.errorMessage}); falling back to classic VM sign-in",
                                            appCtx,
                                        )
                                        deliverCredentialError(
                                            callbackArg,
                                            errType,
                                            "Paradox VM microG fallback (${res.errorMessage})",
                                        )
                                    }
                                }
                                return dummyCancellationReturn(method.returnType)
                            }
                        }

                        VirtualSpaceDebugger.log(
                            "CREDENTIAL",
                            "Blocked host CredentialManager.$mName for $guestPkg (host phone accounts isolated; " +
                                "forcing VM microG/classic fallback) — reason: " +
                                when {
                                    !VirtualMicroGClient.isAvailableForTarget(VirtualMicroGClient.PKG_GMS) ->
                                        "no VM Google back-end imported"
                                    HostAccountBridge.isEnabled(appCtx) ->
                                        "no account available (VM store empty, no pinned phone account)"
                                    else -> "no account available (VM store empty, host bridge off)"
                                },
                            appCtx,
                        )
                        if (args != null) {
                            for (arg in args) {
                                if (arg == null) continue
                                val onError = VirtualSpaceReflect.findMethod(
                                    arg.javaClass,
                                    "onError",
                                    String::class.java,
                                    String::class.java,
                                )
                                if (onError != null) {
                                    mainHandler.post {
                                        deliverCredentialError(
                                            arg,
                                            errType,
                                            "Paradox VM isolated credential store — host phone accounts blocked",
                                        )
                                    }
                                }
                            }
                        }
                        return dummyCancellationReturn(method.returnType)
                    }
                    if (mName == "getCredentialProviderServices" || mName == "getCredentialProviderServicesForTesting") {
                        return emptyList<Any>()
                    }
                    if (mName == "isEnabledCredentialProviderService" || mName == "isServiceEnabled") {
                        return false
                    }
                    return try {
                        if (args == null) method.invoke(origIface) else method.invoke(origIface, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        val target = ite.targetException ?: ite
                        if (target is SecurityException) return defaultReturnFor(method.returnType, null)
                        throw target
                    }
                }
            },
        ) as? IInterface ?: return false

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
        sCache?.put("credential", proxyBinder)

        runCatching {
            val credMgr = context.getSystemService("credential")
            if (credMgr != null) {
                VirtualSpaceReflect.setField(credMgr, "mService", proxyIface)
            }
        }
        return true
    }

    private data class GoogleIdCredentialReq(
        val optionType: String,
        val serverClientId: String,
        val nonce: String,
    )

    private fun extractGoogleIdCredentialRequest(args: Array<Any?>): GoogleIdCredentialReq? {
        for (arg in args) {
            if (arg == null) continue
            val mOpts = VirtualSpaceReflect.findMethod(arg.javaClass, "getCredentialOptions") ?: continue
            val opts = runCatching { mOpts.invoke(arg) as? List<*> }.getOrNull() ?: continue
            for (opt in opts) {
                if (opt == null) continue
                val type = runCatching {
                    VirtualSpaceReflect.findMethod(opt.javaClass, "getType")?.invoke(opt) as? String
                }.getOrNull().orEmpty()
                if (!type.contains("TYPE_GOOGLE_ID_TOKEN", ignoreCase = true) && !type.contains("googleid", ignoreCase = true)) {
                    continue
                }
                val data = runCatching {
                    VirtualSpaceReflect.findMethod(opt.javaClass, "getCredentialRetrievalData")?.invoke(opt) as? Bundle
                }.getOrNull() ?: Bundle()
                var clientId = data.getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_SERVER_CLIENT_ID").orEmpty()
                var nonce = data.getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_NONCE").orEmpty()
                if (clientId.isBlank() || nonce.isBlank()) {
                    for (k in data.keySet()) {
                        val v = data.getString(k) ?: continue
                        if (clientId.isBlank() && k.endsWith("SERVER_CLIENT_ID")) clientId = v
                        if (nonce.isBlank() && k.endsWith("NONCE")) nonce = v
                    }
                }
                if (clientId.isNotBlank()) {
                    return GoogleIdCredentialReq(optionType = type, serverClientId = clientId, nonce = nonce)
                }
            }
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun buildAndroidGetCredentialResponse(
        guestCl: ClassLoader,
        optionType: String,
        res: VirtualMicroGClient.GoogleSignInIpcResult,
    ): Any? = runCatching {
        var dataBundle: Bundle? = null
        // Prefer the guest app's OWN GoogleIdTokenCredential.getData() so every key matches its googleid version 100%!
        runCatching {
            val gidCls = guestCl.loadClass("com.google.android.libraries.identity.googleid.GoogleIdTokenCredential")
            val ctor = gidCls.constructors.firstOrNull { it.parameterTypes.size == 7 }
            if (ctor != null) {
                val instance = ctor.newInstance(
                    res.email,
                    res.idToken,
                    res.displayName.ifBlank { null },
                    res.familyName.ifBlank { null },
                    res.givenName.ifBlank { null },
                    res.photoUrl.takeIf { it.isNotBlank() }?.let { Uri.parse(it) },
                    null,
                )
                dataBundle = VirtualSpaceReflect.findMethod(gidCls, "getData")?.invoke(instance) as? Bundle
            }
        }
        val finalBundle = Bundle(dataBundle ?: Bundle()).apply {
            if (getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID").isNullOrBlank()) {
                putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID", res.email)
            }
            if (getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID_TOKEN").isNullOrBlank()) {
                putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID_TOKEN", res.idToken)
            }
            if (res.displayName.isNotBlank() && getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_DISPLAY_NAME").isNullOrBlank()) {
                putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_DISPLAY_NAME", res.displayName)
            }
            if (res.familyName.isNotBlank() && getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_FAMILY_NAME").isNullOrBlank()) {
                putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_FAMILY_NAME", res.familyName)
            }
            if (res.givenName.isNotBlank() && getString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_GIVEN_NAME").isNullOrBlank()) {
                putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_GIVEN_NAME", res.givenName)
            }
            if (res.photoUrl.isNotBlank() && !containsKey("com.google.android.libraries.identity.googleid.BUNDLE_KEY_PROFILE_PICTURE_URI")) {
                putParcelable("com.google.android.libraries.identity.googleid.BUNDLE_KEY_PROFILE_PICTURE_URI", Uri.parse(res.photoUrl))
            }
        }
        val credCls = Class.forName("android.credentials.Credential")
        val cred = credCls.getConstructor(String::class.java, Bundle::class.java).newInstance(optionType, finalBundle)
        val respCls = Class.forName("android.credentials.GetCredentialResponse")
        respCls.getConstructor(credCls).newInstance(cred)
    }.getOrNull()

    private fun deliverCredentialError(callback: Any, errType: String, message: String) {
        runCatching {
            val onError = VirtualSpaceReflect.findMethod(
                callback.javaClass,
                "onError",
                String::class.java,
                String::class.java,
            )
            VirtualSpaceReflect.invoke(callback, onError, errType, message)
        }
    }

    private fun dummyCancellationReturn(rt: Class<*>): Any? {
        if (rt.isInterface) {
            val dummyBinder = android.os.Binder()
            return Proxy.newProxyInstance(rt.classLoader, arrayOf(rt)) { _, m, _ ->
                if (m.name == "asBinder") dummyBinder else defaultReturnFor(m.returnType, null)
            }
        }
        return defaultReturnFor(rt, null)
    }

    /**
     * Milestone 16-17: Hooks `IPermissionManager` (`permissionmgr`) on Android 11-16 AND disables
     * Android 14-16's in-process `PropertyInvalidatedCache` (`sPermissionCache` &
     * `sPackageNamePermissionCache`) so `Context.checkSelfPermission(GET_ACCOUNTS / ACCOUNT_MANAGER
     * / FAKE_PACKAGE_SIGNATURE / READ_GSERVICES / storage)` returns PERMISSION_GRANTED inside both
     * `:vp0..:vp3` (ticks microG Self-Check cleanly!) and `:vgms`!
     */
    @SuppressLint("PrivateApi")
    private fun hookPermissionManager(context: Context): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.ServiceManager") ?: return false
        val getService = VirtualSpaceReflect.findMethod(smClass, "getService", String::class.java) ?: return false
        val rawBinder = VirtualSpaceReflect.invoke(null, getService, "permissionmgr") as? IBinder ?: return false
        val iface = VirtualSpaceReflect.findClass("android.permission.IPermissionManager") ?: return false
        val stubClass = VirtualSpaceReflect.findClass("android.permission.IPermissionManager\$Stub") ?: return false
        val asInterface = VirtualSpaceReflect.findMethod(stubClass, "asInterface", IBinder::class.java) ?: return false
        val origIface = VirtualSpaceReflect.invoke(null, asInterface, rawBinder) ?: return false

        val proxyIface = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    val mName = method.name
                    val guest = VirtualSpaceRuntime.activeGuest
                    val hasVmContext = guest != null || VirtualSpaceRuntime.companionPackages.isNotEmpty()
                    if (hasVmContext && args != null) {
                        if (mName == "checkPermission" || mName == "checkUidPermission" || mName == "checkDeviceIdentifierAccess") {
                            val perm = args.firstOrNull { it is String && (it in VM_AUTO_GRANTED_ACCOUNT_PERMS || it in VM_AUTO_GRANTED_STORAGE_PERMS) } as? String
                            if (perm != null) {
                                return PackageManager.PERMISSION_GRANTED
                            }
                        }
                        for (i in args.indices) {
                            val s = args[i] as? String
                            if (s != null && ((guest != null && s == guest.packageName) || VirtualSpaceRuntime.companionPackages.containsKey(s))) {
                                args[i] = VirtualSpaceRuntime.hostPackageName
                            }
                        }
                    }
                    return try {
                        if (args == null) method.invoke(origIface) else method.invoke(origIface, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        val target = ite.targetException ?: ite
                        if (target is SecurityException) {
                            return if (mName.startsWith("check")) PackageManager.PERMISSION_DENIED else defaultReturnFor(method.returnType, null)
                        }
                        throw target
                    }
                }
            },
        ) as? IInterface ?: return false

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
        sCache?.put("permissionmgr", proxyBinder)

        // Replace cached ActivityThread.sPermissionManager + PermissionManager instance + disable
        // Android 14-16's in-process PropertyInvalidatedCaches so cached PERMISSION_DENIED values
        // NEVER bypass our IPermissionManager / IActivityManager hooks!
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            VirtualSpaceReflect.setStaticField(atClass, "sPermissionManager", proxyIface)
        }
        runCatching {
            val pmCls = VirtualSpaceReflect.findClass("android.permission.PermissionManager")
            if (pmCls != null) {
                VirtualSpaceReflect.findMethod(pmCls, "disablePermissionCache")?.invoke(null)
                VirtualSpaceReflect.findMethod(pmCls, "disablePackageNamePermissionCache")?.invoke(null)
                for (cacheField in listOf("sPermissionCache", "sPackageNamePermissionCache", "sCheckPermissionCache")) {
                    val cacheObj = VirtualSpaceReflect.getStaticField(pmCls, cacheField)
                    if (cacheObj != null) {
                        VirtualSpaceReflect.findMethod(cacheObj.javaClass, "disableLocal")?.invoke(cacheObj)
                    }
                }
            }
            val permSvc = context.getSystemService("permission")
            if (permSvc != null) {
                VirtualSpaceReflect.setField(permSvc, "mPermissionManager", proxyIface)
            }
        }
        return true
    }

    /**
     * Milestone 17: Hooks `IPermissionChecker` (`permission_checker`) on Android 12-16 so
     * `PermissionChecker.checkSelfPermission` / `ContextCompat.checkSelfPermission` see VM
     * account/storage/signature permissions granted.
     */
    @SuppressLint("PrivateApi")
    private fun hookPermissionChecker(context: Context): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.ServiceManager") ?: return false
        val getService = VirtualSpaceReflect.findMethod(smClass, "getService", String::class.java) ?: return false
        val rawBinder = VirtualSpaceReflect.invoke(null, getService, "permission_checker") as? IBinder ?: return false
        val iface = VirtualSpaceReflect.findClass("android.permission.IPermissionChecker") ?: return false
        val stubClass = VirtualSpaceReflect.findClass("android.permission.IPermissionChecker\$Stub") ?: return false
        val asInterface = VirtualSpaceReflect.findMethod(stubClass, "asInterface", IBinder::class.java) ?: return false
        val origIface = VirtualSpaceReflect.invoke(null, asInterface, rawBinder) ?: return false

        val proxyIface = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    val mName = method.name
                    val hasVmContext = VirtualSpaceRuntime.activeGuest != null || VirtualSpaceRuntime.companionPackages.isNotEmpty()
                    if (hasVmContext && args != null && mName.startsWith("check")) {
                        val perm = args.firstOrNull { it is String && (it in VM_AUTO_GRANTED_ACCOUNT_PERMS || it in VM_AUTO_GRANTED_STORAGE_PERMS) } as? String
                        if (perm != null) {
                            return 0 // PermissionCheckerManager.PERMISSION_GRANTED
                        }
                    }
                    return try {
                        if (args == null) method.invoke(origIface) else method.invoke(origIface, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        val target = ite.targetException ?: ite
                        if (target is SecurityException) {
                            return if (mName.startsWith("check")) 2 else defaultReturnFor(method.returnType, null)
                        }
                        throw target
                    }
                }
            },
        ) as? IInterface ?: return false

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
        sCache?.put("permission_checker", proxyBinder)

        runCatching {
            val checkerMgr = context.getSystemService("permission_checker")
            if (checkerMgr != null) {
                VirtualSpaceReflect.setField(checkerMgr, "mService", proxyIface)
            }
        }
        return true
    }

    @SuppressLint("PrivateApi")
    private fun hookStorageManager(context: Context): Boolean {
        val smClass = VirtualSpaceReflect.findClass("android.os.storage.StorageManager") ?: return false
        // Reset cached static StorageManager.sStorageManager so StorageManager.getVolumeList()
        // fetches our hooked "mount" Binder from ServiceManager.sCache!
        val smBinder = VirtualSpaceReflect.findClass("android.os.ServiceManager")?.let { svcMgr ->
            val getSvc = VirtualSpaceReflect.findMethod(svcMgr, "getService", String::class.java)
            VirtualSpaceReflect.invoke(null, getSvc, "mount") as? IBinder
        }
        val iSmStub = VirtualSpaceReflect.findClass("android.os.storage.IStorageManager\$Stub")
        val asIface = iSmStub?.let { VirtualSpaceReflect.findMethod(it, "asInterface", IBinder::class.java) }
        val proxiedStorage = if (smBinder != null && asIface != null) {
            runCatching { VirtualSpaceReflect.invoke(null, asIface, smBinder) }.getOrNull()
        } else null

        if (proxiedStorage != null) {
            VirtualSpaceReflect.setStaticField(smClass, "sStorageManager", proxiedStorage)
            val hostSm = context.getSystemService(Context.STORAGE_SERVICE)
            if (hostSm != null) {
                VirtualSpaceReflect.setField(hostSm, "mStorageManager", proxiedStorage)
            }
            // Refresh Environment.sCurrentUser so Environment.getExternalStorageDirectory() and
            // Context.getExternalFilesDirs() pick up the updated StorageManager.getVolumeList()
            // (/storage/emulated/0 when ParadoxNativeIo is active, or <vmRootfs>/sdcard fallback).
            runCatching {
                val envCls = VirtualSpaceReflect.findClass("android.os.Environment")
                val initMethod = envCls?.let { VirtualSpaceReflect.findMethod(it, "initForCurrentUser") }
                if (initMethod != null) {
                    VirtualSpaceReflect.invoke(null, initMethod)
                }
            }
            return true
        }
        return false
    }

    @SuppressLint("PrivateApi")
    private fun hookLibcoreOs(context: Context): Boolean {
        val libcoreCls = VirtualSpaceReflect.findClass("libcore.io.Libcore") ?: return false
        val osIface = VirtualSpaceReflect.findClass("libcore.io.Os") ?: return false
        val origOs = VirtualSpaceReflect.getStaticField(libcoreCls, "os") ?: return false
        if (Proxy.isProxyClass(origOs.javaClass)) return true

        val proxyOs = Proxy.newProxyInstance(
            osIface.classLoader,
            arrayOf(osIface),
            object : InvocationHandler {
                override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                    val vmSdcard = VirtualSpaceRuntime.activeVmSdcardDir
                    if (vmSdcard.isNotBlank() && args != null && method.name in LIBCORE_PATH_METHODS) {
                        for (i in args.indices) {
                            val s = args[i] as? String ?: continue
                            val rewritten = VirtualSpaceRuntime.rewriteExternalStoragePath(s, vmSdcard)
                            if (rewritten !== s) {
                                args[i] = rewritten
                            }
                        }
                    }
                    val res = try {
                        if (args == null) method.invoke(origOs) else method.invoke(origOs, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw (ite.targetException ?: ite)
                    }
                    // When Native I/O virtualization is active, reverse-map Os.realpath() back to
                    // /storage/emulated/0 so File.getCanonicalPath() stays clean and authentic!
                    if (ParadoxNativeIo.active &&
                        vmSdcard.isNotBlank() &&
                        method.name == "realpath" &&
                        res is String
                    ) {
                        return VirtualSpaceRuntime.reverseExternalStoragePath(res, vmSdcard)
                    }
                    return res
                }
            },
        )
        val cas = VirtualSpaceReflect.findMethod(libcoreCls, "compareAndSetOs", osIface, osIface)
        val ok = if (cas != null) {
            (VirtualSpaceReflect.invoke(null, cas, origOs, proxyOs) as? Boolean) == true
        } else {
            VirtualSpaceReflect.setStaticField(libcoreCls, "os", proxyOs)
        }
        if (ok) {
            VirtualSpaceDebugger.log("STORAGE", "Installed Libcore.os VM virtual /sdcard path redirector", context)
        }
        return ok
    }

    /**
     * Extracts the requested ContentProvider authority from IActivityManager.getContentProvider* args:
     *  - getContentProvider(caller, callingPackage, name, userId, stable) -> 2nd String (`name`, NOT `callingPackage`!)
     *  - getContentProviderExternal(name, userId, token, tag) -> 1st String (`name`)
     */
    internal fun extractProviderAuthority(methodName: String, args: Array<Any?>, hostPkg: String): String? {
        if (methodName.contains("External", ignoreCase = true)) {
            return args.firstOrNull { it is String && it.isNotBlank() } as? String
        }
        val strings = args.mapNotNull { it as? String }.filter { it.isNotBlank() }
        if (strings.size >= 2) {
            return strings[1]
        }
        return strings.firstOrNull { it != hostPkg }
    }

    @SuppressLint("PrivateApi")
    private fun buildLocalContentProviderHolder(entry: VirtualSpaceRuntime.LocalProviderEntry): Any? {
        return runCatching {
            val holderCls = Class.forName("android.app.ContentProviderHolder")
            val ctor = holderCls.getDeclaredConstructor(ProviderInfo::class.java).apply { isAccessible = true }
            val holder = ctor.newInstance(entry.info)
            VirtualSpaceReflect.setField(holder, "provider", entry.iProvider)
            VirtualSpaceReflect.setField(holder, "noReleaseNeeded", true)
            VirtualSpaceReflect.setField(holder, "mLocal", true)
            holder
        }.getOrNull()
    }

    private fun wrapContentProviderHolder(holder: Any) {
        runCatching {
            val origProv = VirtualSpaceReflect.getField(holder, "provider")
            val cpIface = VirtualSpaceReflect.findClass("android.content.IContentProvider")
            if (origProv != null && cpIface != null && !Proxy.isProxyClass(origProv.javaClass)) {
                val provProxy = createPkgSanitizingProxy(cpIface, origProv, "IContentProvider", swallowSecEx = false)
                VirtualSpaceReflect.setField(holder, "provider", provProxy)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun hookCachedContentProviders(): Boolean {
        val cpIface = VirtualSpaceReflect.findClass("android.content.IContentProvider") ?: return false
        var wrapped = 0
        // 1. Wrap any IContentProvider already cached in ActivityThread.mProviderMap
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val at = VirtualSpaceReflect.invoke(null, VirtualSpaceReflect.findMethod(atClass, "currentActivityThread"))
                ?: return@runCatching
            val map = VirtualSpaceReflect.getField(at, "mProviderMap") as? Map<*, *>
            map?.values?.forEach { rec ->
                if (rec == null) return@forEach
                val prov = VirtualSpaceReflect.getField(rec, "mProvider")
                if (prov != null && !Proxy.isProxyClass(prov.javaClass)) {
                    val proxy = createPkgSanitizingProxy(cpIface, prov, "IContentProvider", swallowSecEx = false)
                    if (VirtualSpaceReflect.setField(rec, "mProvider", proxy)) wrapped++
                }
            }
        }
        // 2. Wrap Settings.Global / Secure / System cached ContentProviderHolder.mContentProvider
        val settingsSubclasses = listOf(
            "android.provider.Settings\$Global",
            "android.provider.Settings\$Secure",
            "android.provider.Settings\$System",
        )
        for (clsName in settingsSubclasses) {
            runCatching {
                val cls = VirtualSpaceReflect.findClass(clsName) ?: return@runCatching
                val cache = VirtualSpaceReflect.getStaticField(cls, "sNameValueCache") ?: return@runCatching
                val holder = VirtualSpaceReflect.getField(cache, "mProviderHolder") ?: return@runCatching
                val prov = VirtualSpaceReflect.getField(holder, "mContentProvider")
                if (prov != null && !Proxy.isProxyClass(prov.javaClass)) {
                    val proxy = createPkgSanitizingProxy(cpIface, prov, "SettingsCP", swallowSecEx = false)
                    if (VirtualSpaceReflect.setField(holder, "mContentProvider", proxy)) wrapped++
                }
            }
        }
        return true
    }

    /**
     * Milestone 18: Hook `WindowManagerGlobal.sWindowManagerService` (`IWindowManager`) and
     * `WindowManagerGlobal.sWindowSession` (`IWindowSession`) so `WindowManager.LayoutParams.packageName`
     * is ALWAYS rewritten from guest package -> host package before reaching system_server.
     *
     * Fixes Android 14-16 `Toast` / `PopupWindow` / `Dialog` crashes such as Kimi's:
     * `SecurityException: Package com.moonshot.kimichat not in UID 11242` in
     * `IWindowSession.addToDisplayAsUser` (`ToastPresenter.addToastView`).
     */
    @SuppressLint("PrivateApi")
    private fun hookWindowManager(context: Context): Boolean {
        val wmgClass = VirtualSpaceReflect.findClass("android.view.WindowManagerGlobal") ?: return false
        val iwmClass = VirtualSpaceReflect.findClass("android.view.IWindowManager")
        val iwsClass = VirtualSpaceReflect.findClass("android.view.IWindowSession")
        var hookedAny = false

        fun sanitizeWindowArgs(args: Array<Any?>?) {
            if (args == null) return
            val hostPkg = VirtualSpaceRuntime.hostPackageName.ifBlank { context.packageName }
            val guestPkg = VirtualSpaceRuntime.activeGuest?.packageName
            for (i in args.indices) {
                val a = args[i] ?: continue
                when (a) {
                    is WindowManager.LayoutParams -> {
                        val lpPkg = a.packageName
                        if (!lpPkg.isNullOrBlank() && lpPkg != hostPkg &&
                            (lpPkg == guestPkg || VirtualSpaceRuntime.companionPackages.containsKey(lpPkg))
                        ) {
                            a.packageName = hostPkg
                        }
                    }
                    is String -> {
                        if (a != hostPkg && (a == guestPkg || VirtualSpaceRuntime.companionPackages.containsKey(a))) {
                            args[i] = hostPkg
                        }
                    }
                }
            }
        }

        fun wrapSession(session: Any): Any {
            if (iwsClass == null || Proxy.isProxyClass(session.javaClass)) return session
            return Proxy.newProxyInstance(
                iwsClass.classLoader,
                arrayOf(iwsClass),
                InvocationHandler { _, method, args ->
                    sanitizeWindowArgs(args)
                    try {
                        if (args == null) method.invoke(session) else method.invoke(session, *args)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        val target = ite.targetException ?: ite
                        if (target is SecurityException && method.name.startsWith("addToDisplay")) {
                            VirtualSpaceDebugger.warn("WMS", "Recovered SecurityException in IWindowSession.${method.name}: ${target.message}", context)
                            return@InvocationHandler defaultReturnFor(method.returnType, null)
                        }
                        throw target
                    }
                },
            )
        }

        // 1. Hook WindowManagerGlobal.sWindowManagerService (intercepts future openSession() calls)
        if (iwmClass != null) {
            runCatching {
                val mGetWms = VirtualSpaceReflect.findMethod(wmgClass, "getWindowManagerService")
                val origWms = VirtualSpaceReflect.getStaticField(wmgClass, "sWindowManagerService")
                    ?: (if (mGetWms != null) VirtualSpaceReflect.invoke(null, mGetWms) else null)
                if (origWms != null && !Proxy.isProxyClass(origWms.javaClass)) {
                    val wmsProxy = Proxy.newProxyInstance(
                        iwmClass.classLoader,
                        arrayOf(iwmClass),
                        InvocationHandler { _, method, args ->
                            sanitizeWindowArgs(args)
                            try {
                                val res = if (args == null) method.invoke(origWms) else method.invoke(origWms, *args)
                                if (res != null && method.name.startsWith("openSession") && iwsClass != null && iwsClass.isInstance(res)) {
                                    wrapSession(res)
                                } else {
                                    res
                                }
                            } catch (ite: java.lang.reflect.InvocationTargetException) {
                                throw (ite.targetException ?: ite)
                            }
                        },
                    )
                    if (VirtualSpaceReflect.setStaticField(wmgClass, "sWindowManagerService", wmsProxy)) {
                        hookedAny = true
                    }
                }
            }
        }

        // 2. Hook already-cached WindowManagerGlobal.sWindowSession (used by ToastPresenter / ViewRootImpl)
        if (iwsClass != null) {
            runCatching {
                val mGetWs = VirtualSpaceReflect.findMethod(wmgClass, "getWindowSession")
                val origWs = VirtualSpaceReflect.getStaticField(wmgClass, "sWindowSession")
                    ?: (if (mGetWs != null) VirtualSpaceReflect.invoke(null, mGetWs) else null)
                if (origWs != null && !Proxy.isProxyClass(origWs.javaClass)) {
                    val wsProxy = wrapSession(origWs)
                    if (VirtualSpaceReflect.setStaticField(wmgClass, "sWindowSession", wsProxy)) {
                        hookedAny = true
                    }
                }
            }
        }
        return hookedAny
    }

    @SuppressLint("PrivateApi")
    private fun hookAppOps(context: Context): Boolean {
        return hookSystemServiceField(context, Context.APP_OPS_SERVICE, "mService", "com.android.internal.app.IAppOpsService", swallowSecEx = false)
    }

    @SuppressLint("PrivateApi")
    private fun hookSystemServiceField(
        context: Context,
        serviceName: String,
        fieldName: String,
        ifaceName: String,
        swallowSecEx: Boolean,
    ): Boolean {
        val mgr = context.getSystemService(serviceName) ?: return false
        val orig = VirtualSpaceReflect.getField(mgr, fieldName) ?: return false
        val iface = VirtualSpaceReflect.findClass(ifaceName) ?: return false
        val proxy = createPkgSanitizingProxy(iface, orig, serviceName, swallowSecEx)
        return VirtualSpaceReflect.setField(mgr, fieldName, proxy)
    }

    @SuppressLint("PrivateApi")
    private fun hookStaticServiceField(
        managerClassName: String,
        staticFieldName: String,
        ifaceName: String,
        swallowSecEx: Boolean,
    ): Boolean {
        val cls = VirtualSpaceReflect.findClass(managerClassName) ?: return false
        VirtualSpaceReflect.findMethod(cls, "getService")?.let { runCatching { VirtualSpaceReflect.invoke(null, it) } }
        val orig = VirtualSpaceReflect.getStaticField(cls, staticFieldName) ?: return false
        val iface = VirtualSpaceReflect.findClass(ifaceName) ?: return false
        val proxy = createPkgSanitizingProxy(iface, orig, managerClassName.substringAfterLast('.'), swallowSecEx)
        return VirtualSpaceReflect.setStaticField(cls, staticFieldName, proxy)
    }

    private fun createPkgSanitizingProxy(
        iface: Class<*>,
        orig: Any,
        tagName: String,
        swallowSecEx: Boolean,
    ): Any = Proxy.newProxyInstance(
        iface.classLoader,
        arrayOf(iface),
        object : InvocationHandler {
            override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? {
                val guest = VirtualSpaceRuntime.activeGuest
                val mName = method.name
                // Milestone 30: swallow "Update Google Play services" notifications so the
                // GoogleApiAvailability nag never reaches the host shade (Modern Ops).
                if (guest != null &&
                    (tagName == Context.NOTIFICATION_SERVICE || tagName.contains("Notification", ignoreCase = true)) &&
                    (mName.startsWith("enqueueNotification") || mName == "notify" ||
                        mName == "createNotificationChannels" || mName.startsWith("enqueue"))
                ) {
                    val textBlob = buildString {
                        args?.forEach { a ->
                            when (a) {
                                is CharSequence -> append(a)
                                is android.app.Notification -> {
                                    append(a.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE) ?: "")
                                    append(a.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT) ?: "")
                                    append(a.tickerText ?: "")
                                }
                                else -> append(a?.toString() ?: "")
                            }
                            append(' ')
                        }
                    }
                    if (textBlob.contains("Update Google Play", ignoreCase = true) ||
                        textBlob.contains("Google Play services", ignoreCase = true) &&
                        textBlob.contains("update", ignoreCase = true)
                    ) {
                        VirtualSpaceDebugger.log(
                            "NOTIFY",
                            "m34: blocked GMS-update notification from ${guest.packageName}: ${textBlob.take(80)}",
                            null,
                        )
                        return defaultReturnFor(method.returnType, null)
                    }
                }
                // Milestone 23: Virtualize IJobScheduler in-process so guest apps (Chrome
                // MinidumpUploadServiceImpl, WorkManager, Firebase, etc.) never hit host
                // JobSchedulerService's "uid X cannot schedule job in <guestPkg>" IllegalArgumentException!
                if (guest != null && tagName == Context.JOB_SCHEDULER_SERVICE &&
                    mName != "asBinder" && mName != "toString" && mName != "hashCode" && mName != "equals"
                ) {
                    return handleVirtualJobSchedulerCall(mName, method.returnType, args, guest.packageName)
                }
                if (guest != null && args != null) {
                    // Auto-grant VM isolated storage AppOps so Environment.isExternalStorageManager() == true
                    // and guest file managers read/write <vmRootfs>/sdcard without host Settings popups!
                    if (tagName == Context.APP_OPS_SERVICE &&
                        (mName == "checkOperation" || mName == "checkOperationRaw" || mName == "noteOperation" ||
                            mName == "startOperation" || mName == "unsafeCheckOp" || mName == "checkOp")
                    ) {
                        val opCode = args.firstOrNull { it is Int } as? Int
                        val opStr = args.firstOrNull { it is String && it.startsWith("android:") } as? String
                        val isStorageOp = (opCode != null && opCode in STORAGE_OP_CODES) ||
                            (opStr != null && ("storage" in opStr || "media" in opStr))
                        if (isStorageOp) {
                            if (method.returnType == Int::class.javaPrimitiveType) {
                                return AppOpsManager.MODE_ALLOWED
                            }
                            if (method.returnType.name == "android.app.SyncNotedAppOp") {
                                val noted = runCatching {
                                    val c = method.returnType.getDeclaredConstructor(
                                        Int::class.javaPrimitiveType,
                                        Int::class.javaPrimitiveType,
                                        String::class.java,
                                        String::class.java,
                                    ).apply { isAccessible = true }
                                    c.newInstance(AppOpsManager.MODE_ALLOWED, opCode ?: 92, null, VirtualSpaceRuntime.hostPackageName)
                                }.getOrNull()
                                if (noted != null) return noted
                            }
                        }
                        // Handle IStorageManager.mkdirs(callingPkg, path) locally inside the VM's isolated
                        // virtual /sdcard (also catches removable SD UUID paths like /storage/3330-3535/...)
                    }
                    if (tagName == "mount" && mName == "mkdirs") {
                        val vmSdcard = VirtualSpaceRuntime.activeVmSdcardDir
                        val rawPath = args.lastOrNull { it is String && it.startsWith("/") } as? String
                        if (vmSdcard.isNotBlank() && !rawPath.isNullOrBlank()) {
                            val rewritten = VirtualSpaceRuntime.rewriteExternalStoragePath(rawPath, vmSdcard)
                            if (rewritten != rawPath || rewritten.startsWith(vmSdcard)) {
                                runCatching { File(rewritten).mkdirs() }
                                return defaultReturnFor(method.returnType, null)
                            }
                        }
                    }
                    // Isolate GMS/GSF ContentObserver registrations (e.g. Play Store GservicesProvider)
                    // before system_server throws Permission Denial on READ_GSERVICES.
                    if ((tagName == "content" || tagName == "ContentResolver.sContentService") &&
                        (mName == "registerContentObserver" || mName == "notifyChange") &&
                        guest.packageName != "com.google.android.gms"
                    ) {
                        val uriAuth = args.firstOrNull { it is android.net.Uri }?.let { (it as android.net.Uri).authority.orEmpty() }.orEmpty()
                        if (uriAuth.startsWith("com.google.android.gsf") || uriAuth.startsWith("com.google.android.gms")) {
                            VirtualSpaceDebugger.warn("SVC/content", "Isolated GMS/GSF $mName($uriAuth)")
                            return defaultReturnFor(method.returnType, null)
                        }
                    }
                    // Localize RestrictionsManager.getApplicationRestrictions so apps like Claude &
                    // Play Store receive a clean empty Bundle instead of host-UID SecurityException.
                    if (tagName == "restrictions" && mName.startsWith("getApplicationRestrictions")) {
                        return android.os.Bundle()
                    }

                    for (i in args.indices) {
                        val arg = args[i]
                        if (arg == guest.packageName) {
                            args[i] = VirtualSpaceRuntime.hostPackageName
                        } else if (arg != null && arg.javaClass.name == "android.content.AttributionSource") {
                            VirtualSpaceRuntime.sanitizeAttributionSource(arg)
                        }
                    }
                }
                return try {
                    val result = if (args == null) method.invoke(orig) else method.invoke(orig, *args)
                    // Redirect ALL StorageVolumes into VM's isolated <vmRootfs>/sdcard and collapse
                    // removable SD volumes (e.g. /storage/3330-3535) so Environment.getExternalDirs(),
                    // Context.getExternalFilesDirs(), and native fopen() ONLY see writable VM storage!
                    // Milestone 24: When libparadox_io.so is active, expose clean `/storage/emulated/0`
                    // (native GOT/PLT hooks transparently map all I/O to `<vmRootfs>/sdcard`);
                    // otherwise (e.g. anti-cheat stealth mode) fall back to direct `<vmRootfs>/sdcard`.
                    if (tagName == "mount" && mName == "getVolumeList" && result is Array<*>) {
                        val vmSdcard = VirtualSpaceRuntime.activeVmSdcardDir
                        if (vmSdcard.isNotBlank()) {
                            File(vmSdcard).mkdirs()
                            val exposedDir = File(
                                if (ParadoxNativeIo.active) "/storage/emulated/0" else vmSdcard,
                            )
                            var primaryVol: StorageVolume? = null
                            for (vol in result) {
                                if (vol is StorageVolume) {
                                    VirtualSpaceReflect.setField(vol, "mPath", exposedDir)
                                    VirtualSpaceReflect.setField(vol, "mInternalPath", exposedDir)
                                    if (primaryVol == null && vol.isPrimary) {
                                        primaryVol = vol
                                    }
                                }
                            }
                            if (primaryVol != null && result.size > 1) {
                                val single = java.lang.reflect.Array.newInstance(StorageVolume::class.java, 1)
                                java.lang.reflect.Array.set(single, 0, primaryVol)
                                return single
                            }
                        }
                    }
                    result
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    val target = ite.targetException ?: ite
                    if (swallowSecEx && isRecoverableUidPackageMismatch(target)) {
                        VirtualSpaceDebugger.warn("SVC/$tagName", "Recovered ${target.javaClass.simpleName} in $mName: ${target.message}")
                        // BiometricManager.canAuthenticate returns BIOMETRIC_ERROR_NO_HARDWARE (12) on error,
                        // never 0 (BIOMETRIC_SUCCESS), so Chromium won't attempt a broken biometric prompt!
                        if ((tagName == "auth" || tagName == "biometric") &&
                            mName == "canAuthenticate" &&
                            (method.returnType == Int::class.javaPrimitiveType || method.returnType == java.lang.Integer::class.java)
                        ) {
                            return 12 // BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
                        }
                        return defaultReturnFor(method.returnType, null)
                    }
                    throw target
                }
            }
        },
    )

    @SuppressLint("PrivateApi")
    private fun handleVirtualJobSchedulerCall(
        mName: String,
        returnType: Class<*>,
        args: Array<Any?>?,
        guestPkg: String,
    ): Any? {
        val a = args ?: emptyArray()
        // On Android 14-16 IJobScheduler, namespace is always parameter 0 (null for default namespace).
        // Using getOrNull(0) avoids mistaking scheduleAsPackage's packageName/tag args for a namespace!
        val ns = a.getOrNull(0) as? String
        val jobInfo = a.firstOrNull { it is android.app.job.JobInfo } as? android.app.job.JobInfo
        val jobId = (a.firstOrNull { it is Int } as? Int) ?: -1

        return when (mName) {
            "schedule", "enqueue", "scheduleAsPackage", "scheduleInNamespace", "enqueueInNamespace" -> {
                val result = if (jobInfo != null) {
                    virtualJobStore.schedule(ns, jobInfo.id, jobInfo)
                } else {
                    android.app.job.JobScheduler.RESULT_SUCCESS
                }
                val n = virtualJobScheduleCount.incrementAndGet()
                if (n == 1 || n % 20 == 0) {
                    VirtualSpaceDebugger.log(
                        "JOB",
                        "Virtualized JobScheduler.$mName(id=${jobInfo?.id}, svc=${jobInfo?.service?.className}, count=$n) for $guestPkg",
                    )
                }
                result
            }
            "cancel", "cancelInNamespace" -> {
                if (jobId >= 0) virtualJobStore.cancel(ns, jobId)
                defaultReturnFor(returnType, null)
            }
            "cancelAll" -> {
                virtualJobStore.cancelAll()
                defaultReturnFor(returnType, null)
            }
            "cancelAllInNamespace" -> {
                virtualJobStore.cancelAllInNamespace(ns)
                defaultReturnFor(returnType, null)
            }
            "getPendingJob", "getPendingJobInNamespace" -> {
                if (jobId >= 0) virtualJobStore.getPendingJob(ns, jobId) else null
            }
            "getAllPendingJobsInNamespace" -> {
                wrapJobInfoList(returnType, virtualJobStore.getPendingJobsInNamespace(ns))
            }
            "getAllPendingJobs", "getAllPendingJobsAsUser" -> {
                if (Map::class.java.isAssignableFrom(returnType)) {
                    val map = LinkedHashMap<String?, Any?>()
                    for ((k, list) in virtualJobStore.getAllPendingJobsByNamespace()) {
                        map[k.ifEmpty { null }] = buildJobParceledListSlice(list)
                    }
                    map
                } else {
                    wrapJobInfoList(returnType, virtualJobStore.getAllPendingJobsFlat())
                }
            }
            "getPendingJobReason", "getPendingJobReasonInNamespace" -> {
                if (jobId >= 0 && virtualJobStore.getPendingJob(ns, jobId) != null) 0 else -2
            }
            "getPendingJobReasons", "getPendingJobReasonsInNamespace" -> {
                if (jobId >= 0 && virtualJobStore.getPendingJob(ns, jobId) != null) intArrayOf(0) else intArrayOf()
            }
            "canRunUserInitiatedJobs", "hasRunUserInitiatedJobsPermission" -> true
            else -> defaultReturnFor(returnType, null)
        }
    }

    @SuppressLint("PrivateApi")
    private fun buildJobParceledListSlice(items: List<android.app.job.JobInfo>): Any? = runCatching {
        val cls = Class.forName("android.content.pm.ParceledListSlice")
        cls.getConstructor(List::class.java).newInstance(ArrayList(items))
    }.getOrNull()

    private fun wrapJobInfoList(returnType: Class<*>, items: List<android.app.job.JobInfo>): Any? {
        if (returnType.name == "android.content.pm.ParceledListSlice") {
            return buildJobParceledListSlice(items) ?: defaultReturnFor(returnType, null)
        }
        if (List::class.java.isAssignableFrom(returnType)) {
            return ArrayList(items)
        }
        return defaultReturnFor(returnType, null)
    }

    @SuppressLint("PrivateApi")
    private fun buildPlayStoreInstallSourceInfo(): Any? = runCatching {
        val cls = VirtualSpaceReflect.findClass("android.content.pm.InstallSourceInfo") ?: return@runCatching null
        val vending = "com.android.vending"
        for (ctor in cls.declaredConstructors) {
            ctor.isAccessible = true
            val pt = ctor.parameterTypes
            val allSimple = pt.all {
                it == String::class.java ||
                    it == Int::class.javaPrimitiveType ||
                    it.name == "android.content.pm.SigningInfo"
            }
            if (allSimple && pt.size >= 4) {
                val initArgs = Array<Any?>(pt.size) { idx ->
                    when {
                        pt[idx] == Int::class.javaPrimitiveType -> 2 // PACKAGE_SOURCE_STORE
                        pt[idx] == String::class.java -> vending
                        else -> null
                    }
                }
                return@runCatching ctor.newInstance(*initArgs)
            }
        }
        null
    }.getOrNull()

    internal fun defaultReturnFor(returnType: Class<*>, componentFallback: ComponentName?): Any? {
        // Milestone 20: NEVER return null for array return types (e.g., AppWidgetManager.getAppWidgetIds()
        // returns int[] — returning null crashed Opera Beta with "Attempt to get length of null array"!).
        if (returnType.isArray) {
            return runCatching {
                java.lang.reflect.Array.newInstance(returnType.componentType!!, 0)
            }.getOrNull()
        }
        if (returnType.name == "android.content.pm.ParceledListSlice" ||
            returnType.name == "android.content.pm.StringParceledListSlice"
        ) {
            return runCatching {
                val emptyMethod = VirtualSpaceReflect.findMethod(returnType, "emptyList")
                if (emptyMethod != null) {
                    VirtualSpaceReflect.invoke(null, emptyMethod)
                } else {
                    val ctor = returnType.getConstructor(List::class.java)
                    ctor.newInstance(emptyList<Any>())
                }
            }.getOrNull()
        }
        return when (returnType) {
            Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java -> false
            Int::class.javaPrimitiveType, java.lang.Integer::class.java -> 0
            Long::class.javaPrimitiveType, java.lang.Long::class.java -> 0L
            Float::class.javaPrimitiveType, java.lang.Float::class.java -> 0f
            Double::class.javaPrimitiveType, java.lang.Double::class.java -> 0.0
            List::class.java, Collection::class.java -> emptyList<Any>()
            Map::class.java -> emptyMap<Any, Any>()
            Set::class.java -> emptySet<Any>()
            android.os.Bundle::class.java -> android.os.Bundle()
            android.os.LocaleList::class.java -> android.os.LocaleList.getEmptyLocaleList()
            ComponentName::class.java -> componentFallback
            else -> null
        }
    }
}
