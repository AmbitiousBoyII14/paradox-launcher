/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import dalvik.system.PathClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Maps virtual process slots (0..3 -> :vp0..:vp3) and Android launch modes to pre-registered
 * stub proxy Activities declared in AndroidManifest.xml.
 *
 * Milestone 18: Tracks live guest Activity class ownership per stub so two DIFFERENT guest
 * Activities that both declare singleTask/singleTop (e.g. Opera Beta's BrowserActivity ->
 * WelcomeActivity) NEVER collide on the same StubActivityP{s}SingleTask and collapse into a
 * stray onNewIntent() instead of launching the new Activity.
 */
object StubActivityRegistry {
    const val SLOT_COUNT = 4

    /** stubClassName -> live guest Activity class name currently hosted in that singleTask/singleTop stub */
    private val activeStubOwners = ConcurrentHashMap<String, String>()

    /** guest Activity class name -> most recent stubClassName hosting it (used for in-VM OAuth callbacks) */
    private val guestToStubMap = ConcurrentHashMap<String, String>()

    /** Most recently resumed/launched guest Activity class in this :vpX process */
    @Volatile
    var topGuestActivityName: String? = null
        private set

    fun stubClassForGuestActivity(guestClassName: String?): String? {
        val g = guestClassName?.trim().orEmpty()
        return if (g.isEmpty()) null else guestToStubMap[g]
    }

    fun trampolineForSlot(slot: Int): Class<out Activity> = when (slot.mod(SLOT_COUNT)) {
        0 -> VirtualLaunchTrampolineP0::class.java
        1 -> VirtualLaunchTrampolineP1::class.java
        2 -> VirtualLaunchTrampolineP2::class.java
        else -> VirtualLaunchTrampolineP3::class.java
    }

    fun isPortraitOrientation(orientation: Int): Boolean = when (orientation) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
        -> true
        else -> false
    }

    fun isLandscapeOrientation(orientation: Int): Boolean = when (orientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
        -> true
        else -> false
    }

    internal fun standardStubForSlot(s: Int): Class<out Activity> = when (s.mod(SLOT_COUNT)) {
        0 -> StubActivityP0::class.java
        1 -> StubActivityP1::class.java
        2 -> StubActivityP2::class.java
        else -> StubActivityP3::class.java
    }

    private fun singleTopStubForSlot(s: Int): Class<out Activity> = when (s) {
        0 -> StubActivityP0SingleTop::class.java
        1 -> StubActivityP1SingleTop::class.java
        2 -> StubActivityP2SingleTop::class.java
        else -> StubActivityP3SingleTop::class.java
    }

    private fun singleTaskStubForSlot(s: Int): Class<out Activity> = when (s) {
        0 -> StubActivityP0SingleTask::class.java
        1 -> StubActivityP1SingleTask::class.java
        2 -> StubActivityP2SingleTask::class.java
        else -> StubActivityP3SingleTask::class.java
    }

    /**
     * Pure JVM-testable collision resolver: returns whether a singleTask/singleTop stub is free
     * or already owned by [targetClassName]. If owned by a DIFFERENT guest Activity, callers must
     * fall back to the standard stub so Android ATMS launches a fresh Activity instance.
     */
    /**
     * v2.13, pure and JVM-testable: should this stub unmount a REMOUNTED guest instead of running it?
     *
     * The 13:21 crash is the case this exists for:
     *   RuntimeException: Unable to start activity
     *     ComponentInfo{com.paradox.vp/com.paradox.vm.vspace.StubActivityP0SingleTask}:
     *     Fragment$InstantiationException: Unable to instantiate fragment ug9
     * An obfuscated Gmail fragment name arrived with a restored task — Android had kept the task and
     * its FragmentState, our :vp process was gone, and the fragment was resolved against the HOST's
     * class loader, which has no Gmail classes at all.
     *
     * Worse than the crash is the near-miss: when a stub has NO live guest but arrives with restored
     * fragment state, whatever we do next paints into a frame the user reads as "the app", while the
     * app itself is long dead. That is the black window.
     *
     * Returns true when the stub must tear itself down (finishAndRemoveTask) rather than continue.
     */
    internal fun isStaleRestoredStub(
        hasActiveGuest: Boolean,
        hasRestoredFragmentState: Boolean,
        hasWrappedTargetIntent: Boolean,
    ): Boolean = !hasActiveGuest && (hasRestoredFragmentState || !hasWrappedTargetIntent)

    internal fun isStubAvailableForGuest(
        stubClassName: String,
        targetClassName: String?,
        owners: Map<String, String> = activeStubOwners,
    ): Boolean {
        val target = targetClassName?.trim().orEmpty()
        if (target.isEmpty()) return true
        val existingOwner = owners[stubClassName] ?: return true
        return existingOwner == target
    }

    /**
     * Pure JVM-testable helper: when a guest launches a DIFFERENT Activity class than the currently
     * resumed Activity, outer stub wrapper intents must NOT copy FLAG_ACTIVITY_SINGLE_TOP /
     * FLAG_ACTIVITY_CLEAR_TOP — otherwise ATMS may collapse the stub into NewIntentItem instead of
     * launching the target Activity.
     */
    internal fun shouldStripOuterSingleTopFlags(
        targetClassName: String?,
        currentTopClassName: String?,
    ): Boolean {
        val target = targetClassName?.trim().orEmpty()
        val top = currentTopClassName?.trim().orEmpty()
        return target.isNotEmpty() && top.isNotEmpty() && target != top
    }

    fun recordStubLaunch(stubClass: Class<out Activity>, guestClassName: String?) {
        val guest = guestClassName?.trim().orEmpty()
        if (guest.isEmpty()) return
        val name = stubClass.name
        guestToStubMap[guest] = name
        if (name.endsWith("SingleTask") || name.endsWith("SingleTop")) {
            activeStubOwners.putIfAbsent(name, guest)
        }
    }

    fun onGuestActivityResumed(guestClassName: String?) {
        val guest = guestClassName?.trim().orEmpty()
        if (guest.isNotEmpty()) {
            topGuestActivityName = guest
        }
    }

    fun onGuestActivityDestroyed(guestClassName: String?) {
        val guest = guestClassName?.trim().orEmpty()
        if (guest.isEmpty()) return
        activeStubOwners.entries.removeIf { it.value == guest }
        guestToStubMap.remove(guest)
        if (topGuestActivityName == guest) {
            topGuestActivityName = null
        }
    }

    fun resetForNewGuestProcess() {
        activeStubOwners.clear()
        guestToStubMap.clear()
        topGuestActivityName = null
    }

    fun pickStub(slot: Int, ai: ActivityInfo): Class<out Activity> {
        val s = slot.mod(SLOT_COUNT)
        val targetName = ai.name.orEmpty()
        // Prioritize orientation-matched stubs so ATMS allocates the window in the exact
        // Portrait or Landscape orientation BEFORE Activity.onCreate() / Native EGL init!
        if (isPortraitOrientation(ai.screenOrientation)) {
            return when (s) {
                0 -> StubActivityP0Portrait::class.java
                1 -> StubActivityP1Portrait::class.java
                2 -> StubActivityP2Portrait::class.java
                else -> StubActivityP3Portrait::class.java
            }
        }
        if (isLandscapeOrientation(ai.screenOrientation)) {
            return when (s) {
                0 -> StubActivityP0Landscape::class.java
                1 -> StubActivityP1Landscape::class.java
                2 -> StubActivityP2Landscape::class.java
                else -> StubActivityP3Landscape::class.java
            }
        }
        return when (ai.launchMode) {
            ActivityInfo.LAUNCH_SINGLE_TOP -> {
                val preferred = singleTopStubForSlot(s)
                if (isStubAvailableForGuest(preferred.name, targetName)) preferred else standardStubForSlot(s)
            }
            ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE -> {
                val preferred = singleTaskStubForSlot(s)
                if (isStubAvailableForGuest(preferred.name, targetName)) preferred else standardStubForSlot(s)
            }
            else -> standardStubForSlot(s)
        }
    }

    /**
     * Milestone 26: Pure JVM parser — extracts the virtual slot index from a stub/trampoline class
     * name ("StubActivityP2Landscape" -> 2, "VirtualLaunchTrampolineP3" -> 3, unknown -> 0).
     */
    /**
     * m45: pure tracker that records which slots have drawn a real first frame, so the main
     * process's LATE_LOADER reaper ([com.paradox.vm.vspace.VirtualSpaceLauncher.reapLateLoaders])
     * can tell "slow but working" apart from "frozen on its loading screen".
     *
     * Deliberately a separate object from the slot bookkeeping in VirtualSpaceLauncher: the
     * render watchdog runs inside a :vpX process, the reaper in the main process, and they must
     * never share mutable state.
     */
    internal object RenderTracker {
        private val rendered = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

        fun markRendered(slot: Int) {
            if (slot >= 0) rendered += slot
        }

        fun hasRendered(slot: Int): Boolean = slot in rendered

        fun clear(slot: Int) {
            rendered -= slot
        }

        fun snapshot(): Set<Int> = HashSet(rendered)
    }

    internal fun slotIndexForStubClassName(className: String?): Int {
        val name = className.orEmpty()
        // First capital 'P' in "StubActivityP2Landscape"/"VirtualLaunchTrampolineP3" is the slot
        // marker ("Portrait"/"SingleTask" suffixes never appear before it).
        val pIdx = name.indexOf('P')
        if (pIdx >= 0 && pIdx + 1 < name.length && name[pIdx + 1].isDigit()) {
            val digit = name[pIdx + 1] - '0'
            if (digit < SLOT_COUNT) return digit
        }
        return 0
    }
}

/**
 * Lightweight launch trampoline executing inside isolated :vp0..:vp3 process.
 *
 * Shows an instant White & Cyan launch screen and runs heavy APK/DEX/split preparation off
 * the UI thread so large APKs & multi-split games never appear frozen or trigger ANRs.
 */
abstract class BaseVirtualLaunchTrampoline : Activity() {
    protected abstract val slotIndex: Int

    @Volatile private var launchCancelled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val vmId = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_VM_ID).orEmpty()
        val guestPkg = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG).orEmpty()
        val guestLabel = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL).orEmpty().ifBlank { guestPkg }
        val apkPath = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_APK_PATH).orEmpty()
        val splitPaths = intent.getStringArrayExtra(VirtualSpaceRuntime.EXTRA_SPLIT_PATHS) ?: emptyArray()
        val libDir = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_LIB_DIR).orEmpty()
        val dataDir = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_DATA_DIR).orEmpty()
        val targetActivity = intent.getStringExtra(VirtualSpaceRuntime.EXTRA_TARGET_ACTIVITY).orEmpty()

        VirtualSpaceDebugger.log("LAUNCH", "Trampoline[:vp$slotIndex] starting $guestLabel ($guestPkg) target=$targetActivity", applicationContext)
        // v31: this launch is genuinely under way, so it must not count against the relaunch budget.
        runCatching { VirtualSpaceLauncher.noteSlotHandedToGuest(guestPkg) }

        // Instant fast-path if this guest is already loaded inside :vp$slotIndex
        val existing = VirtualSpaceRuntime.activeGuest
        if (existing != null && existing.packageName == guestPkg && existing.apkPath == apkPath) {
            handoffToGuest(existing, guestLabel, guestPkg, apkPath)
            return
        }

        // Render an instant (< 2 ms) White & Cyan loading view featuring the guest app's real icon
        setContentView(buildFastSplashView(guestLabel, guestPkg, apkPath, splitPaths))

        val appCtx = applicationContext
        Thread(
            {
                try {
                    val preload = VirtualSpaceRuntime.prepareGuestPreload(
                        hostContext = appCtx,
                        vmId = vmId,
                        guestPkg = guestPkg,
                        guestLabel = guestLabel,
                        apkPath = apkPath,
                        splitPaths = splitPaths,
                        libDir = libDir,
                        dataDir = dataDir,
                        preferredActivity = targetActivity,
                        slot = slotIndex,
                    )
                    if (launchCancelled || isFinishing || isDestroyed) return@Thread
                    runOnUiThread {
                        if (launchCancelled || isFinishing || isDestroyed) return@runOnUiThread
                        try {
                            val loaded = VirtualSpaceRuntime.finalizeGuestOnMainThread(appCtx, preload, slotIndex)
                            handoffToGuest(loaded, guestLabel, guestPkg, apkPath)
                        } catch (t: Throwable) {
                            handleLaunchFailure(guestLabel, guestPkg, apkPath, t)
                        }
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        handleLaunchFailure(guestLabel, guestPkg, apkPath, t)
                    }
                }
            },
            "paradox-preload-vp$slotIndex",
        ).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    override fun onDestroy() {
        launchCancelled = true
        super.onDestroy()
    }

    private fun handoffToGuest(
        loaded: VirtualSpaceRuntime.LoadedGuestApp,
        guestLabel: String,
        guestPkg: String,
        apkPath: String,
    ) {
        try {
            val launchActName = loaded.launcherActivity
            if (launchActName.isBlank()) {
                throw IllegalStateException("No launchable Activity found in $guestLabel ($guestPkg)")
            }

            val targetAi = loaded.activities[launchActName] ?: ActivityInfo().apply {
                packageName = loaded.packageName
                name = launchActName
                applicationInfo = loaded.applicationInfo
                processName = loaded.applicationInfo.processName
                theme = loaded.applicationInfo.theme
                exported = true
                enabled = true
            }

            val realGuestIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(loaded.packageName, launchActName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val stubIntent = VirtualSpaceRuntime.buildStubLaunchIntent(
                context = this,
                targetIntent = realGuestIntent,
                targetActivityInfo = targetAi,
                slot = slotIndex,
            )

            VirtualSpaceDebugger.log("LAUNCH", "Trampoline[:vp$slotIndex] handoff -> ${loaded.packageName}/$launchActName via ${stubIntent.component?.shortClassName}", applicationContext)
            startActivity(stubIntent)
            overridePendingTransition(0, 0)
            finish()
        } catch (t: Throwable) {
            handleLaunchFailure(guestLabel, guestPkg, apkPath, t)
        }
    }

    private fun handleLaunchFailure(
        guestLabel: String,
        guestPkg: String,
        apkPath: String,
        t: Throwable,
    ) {
        VirtualSpaceDebugger.recordCrash(applicationContext, guestLabel, guestPkg, "Trampoline[:vp$slotIndex]", t)
        VirtualSpaceCrashActivity.openFromCrash(
            context = applicationContext,
            guestLabel = guestLabel,
            guestPkg = guestPkg,
            apkPath = apkPath,
            errorTitle = "Could not launch $guestLabel",
            throwable = t,
            slotIndex = slotIndex,
        )
        finishAndRemoveTask()
    }

    @Suppress("DEPRECATION")
    private fun buildFastSplashView(
        guestLabel: String,
        guestPkg: String,
        apkPath: String,
        splitPaths: Array<String>,
    ): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val splitCount = splitPaths.size

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }

        // Sleek rounded White & Cyan-framed icon container displaying the real APK icon while loading
        val iconFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2FCFE"))
                setStroke(dp(2), Color.parseColor("#B2EBF2"))
                cornerRadius = dp(24).toFloat()
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            elevation = dp(4).toFloat()
        }

        val initialText = TextView(this).apply {
            text = guestLabel.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            setTextColor(Color.parseColor("#00ACC1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        iconFrame.addView(
            initialText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val iconImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        iconFrame.addView(
            iconImage,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Instant < 2 ms load from cached icon.png right next to base.apk
        val apkFile = File(apkPath)
        val cachedIconFile = apkFile.parentFile?.let { File(it, "icon.png") }
        val instantBmp = if (cachedIconFile != null && cachedIconFile.isFile && cachedIconFile.length() > 32) {
            runCatching { BitmapFactory.decodeFile(cachedIconFile.absolutePath) }.getOrNull()
        } else null

        if (instantBmp != null) {
            iconImage.setImageBitmap(instantBmp)
            iconImage.visibility = View.VISIBLE
            initialText.visibility = View.GONE
        } else if (apkFile.isFile) {
            // Decode real APK icon asynchronously (and cache icon.png for instant future launches)
            val appCtx = applicationContext
            Thread(
                {
                    val bmp = runCatching {
                        val pm = appCtx.packageManager
                        var decoded: Bitmap? = null
                        val pi = pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
                        val ai = pi?.applicationInfo
                        if (ai != null) {
                            ai.sourceDir = apkFile.absolutePath
                            ai.publicSourceDir = apkFile.absolutePath
                            if (splitPaths.isNotEmpty()) {
                                ai.splitSourceDirs = splitPaths
                                ai.splitPublicSourceDirs = splitPaths
                            }
                            decoded = drawableToSplashBitmap(ai.loadIcon(pm))
                        }
                        if (decoded == null && guestPkg.isNotBlank()) {
                            decoded = runCatching {
                                drawableToSplashBitmap(pm.getApplicationIcon(guestPkg))
                            }.getOrNull()
                        }
                        if (decoded != null && cachedIconFile != null) {
                            runCatching {
                                cachedIconFile.outputStream().use { out ->
                                    decoded.compress(Bitmap.CompressFormat.PNG, 95, out)
                                }
                                cachedIconFile.setReadable(true, false)
                            }
                        }
                        decoded
                    }.getOrNull()
                    if (bmp != null && !launchCancelled && !isFinishing && !isDestroyed) {
                        runOnUiThread {
                            if (!launchCancelled && !isFinishing && !isDestroyed) {
                                iconImage.setImageBitmap(bmp)
                                iconImage.alpha = 0f
                                iconImage.visibility = View.VISIBLE
                                initialText.visibility = View.GONE
                                iconImage.animate().alpha(1f).setDuration(140L).start()
                            }
                        }
                    }
                },
                "paradox-splash-icon",
            ).apply {
                isDaemon = true
                start()
            }
        }

        root.addView(
            iconFrame,
            LinearLayout.LayoutParams(dp(92), dp(92)).apply {
                bottomMargin = dp(20)
            },
        )

        val badge = TextView(this).apply {
            text = "PARADOX VM"
            setTextColor(Color.parseColor("#00ACC1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
        }
        root.addView(badge)

        val title = TextView(this).apply {
            text = "Launching $guestLabel"
            setTextColor(Color.parseColor("#0D1B2A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = if (splitCount > 0) {
                "Preparing isolated VM sandbox ($splitCount splits)..."
            } else {
                "Preparing isolated VM sandbox..."
            }
            setTextColor(Color.parseColor("#546E7A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        root.addView(subtitle)

        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#00BCD4"))
        }
        root.addView(spinner, LinearLayout.LayoutParams(dp(40), dp(40)))
        return root
    }

    private fun drawableToSplashBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val w = drawable.intrinsicWidth.coerceIn(64, 192)
        val h = drawable.intrinsicHeight.coerceIn(64, 192)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }
}

class VirtualLaunchTrampolineP0 : BaseVirtualLaunchTrampoline() { override val slotIndex = 0 }
class VirtualLaunchTrampolineP1 : BaseVirtualLaunchTrampoline() { override val slotIndex = 1 }
class VirtualLaunchTrampolineP2 : BaseVirtualLaunchTrampoline() { override val slotIndex = 2 }
class VirtualLaunchTrampolineP3 : BaseVirtualLaunchTrampoline() { override val slotIndex = 3 }

/**
 * Pre-registered Stub Proxy Activities.
 * If this class's own onCreate() ever executes directly, ActivityThread.mH did NOT unwrap the
 * LaunchActivityItem — instead of showing a blank screen, immediately record diagnostics and recover!
 */
open class BaseStubActivity : Activity() {
    companion object {
        /** Dedup: one Games auth prime attempt per guest package per process lifetime. */
        private val gamesAuthPrimedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** m34: per-package mint attempt counter — caps the retry loop (idTokenLen==0 retries). */
        private val gamesAuthAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

        private val gamesAuthExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "paradox-games-auth").apply { isDaemon = true }
        }

        /**
         * m35/m36: the result payload the real chain returns:
         *  - m35: microG's games signIn consumes EXTRA_ACCOUNT ("com.google.android.gms.games.ACCOUNT")
         *    from GamesSignInRequest.previousStepResolutionResult.
         *  - m36: the auth.api layer that DRIVES GamesSignInClient.signIn needs the
         *    AuthSignInActivity contract — googleSignInStatus (Status SUCCESS) +
         *    googleSignInAccount (GoogleSignInAccount with the VM account + games scopes). From
         *    the 16:27 logs: with a bare RESULT_OK the SDK's sign-in layer reads missing extras,
         *    treats the resolution as CANCELED, and the games signIn transaction NEVER transacts
         *    (no "m35: GamesConnect signIn txn" marker anywhere) -> watchdog SIGKILL.
         */
        private fun buildGamesAuthStubResult(isGamesAuth: Boolean, context: Context): Intent {
            val result = Intent()
            if (isGamesAuth) {
                val vmAccount = VirtualAccountManager.getAccounts("com.google").firstOrNull()
                    ?: VirtualAccountManager.getAccounts(null).firstOrNull()
                if (vmAccount != null) {
                    result.putExtra(VgmsServiceStubPolicy.GAMES_EXTRA_ACCOUNT, vmAccount)
                    appendAuthSignInResultExtras(result, vmAccount, context)
                }
            }
            return result
        }

        /**
         * m36: attach the microG AuthSignInActivity result extras. Built with microG's OWN classes
         * (loaded from the microG guest APK via a cached PathClassLoader — available in both the
         * fresh-slot and busy-slot paths) so the SafeParcelable wire format matches what the
         * SDK's bundled play-services-auth copy reads (@Field indices are the cross-version
         * contract). Falls back to the m35 payload on any failure.
         */
        private fun appendAuthSignInResultExtras(
            result: Intent,
            account: android.accounts.Account,
            context: Context,
        ) {
            runCatching {
                val cl = microGResultClassLoader(context) ?: return
                // Status SUCCESS (m34 pattern: static field first, ctor(int) fallback)
                val statusCls = cl.loadClass("com.google.android.gms.common.api.Status")
                val status = runCatching {
                    statusCls.getDeclaredField("SUCCESS").get(null)
                }.getOrElse {
                    statusCls.getConstructor(Int::class.javaPrimitiveType!!).newInstance(0)
                }
                // GoogleSignInAccount.fromAccountAndScopes(account, scopes)
                // — microG's factory fills id/email/displayName/obfuscatedIdentifier + grantedScopes.
                // m37 fix (from the 16:54 log): the m36 vararg call died with
                // "argument 3 has type Scope[], got Object[]" — Kotlin built an untyped array, so
                // the payload never landed and the SDK still never transacted. Primary path now
                // uses the Set<Scope> overload (no varargs); fallback builds a genuinely-typed
                // Scope[] via Array.newInstance.
                val gsiaCls = cl.loadClass("com.google.android.gms.auth.api.signin.GoogleSignInAccount")
                val scopeCls = cl.loadClass("com.google.android.gms.common.api.Scope")
                val scopeCtor = scopeCls.getConstructor(String::class.java)
                val gamesLite = scopeCtor.newInstance("oauth2:https://www.googleapis.com/auth/games_lite")
                val games = scopeCtor.newInstance("oauth2:https://www.googleapis.com/auth/games")
                val gsia: Any = runCatching {
                    val scopes = java.util.LinkedHashSet<Any?>()
                    scopes.add(gamesLite)
                    scopes.add(games)
                    gsiaCls.getMethod(
                        "fromAccountAndScopes",
                        android.accounts.Account::class.java,
                        java.util.Set::class.java,
                    ).invoke(null, account, scopes)
                }.getOrElse {
                    val scopesArr = java.lang.reflect.Array.newInstance(scopeCls, 2)
                    java.lang.reflect.Array.set(scopesArr, 0, gamesLite)
                    java.lang.reflect.Array.set(scopesArr, 1, games)
                    gsiaCls.getMethod(
                        "fromAccountAndScopes",
                        android.accounts.Account::class.java,
                        scopeCls,
                        scopesArr.javaClass,
                    ).invoke(null, account, gamesLite, scopesArr)
                }
                result.putExtra(VgmsServiceStubPolicy.AUTH_SIGN_IN_STATUS_EXTRA, status as android.os.Parcelable)
                result.putExtra(VgmsServiceStubPolicy.AUTH_SIGN_IN_ACCOUNT_EXTRA, gsia as android.os.Parcelable)
                VirtualSpaceDebugger.log(
                    "FRESH_STUB",
                    "m36: instant-OK result carries googleSignInStatus+googleSignInAccount (email=${account.name}, games scopes granted)",
                    context,
                )
            }.onFailure { t ->
                val root = VirtualSpaceDebugger.rootCause(t)
                VirtualSpaceDebugger.warn(
                    "FRESH_STUB",
                    "m36: auth.api result extras build failed: ${root.javaClass.simpleName}: ${root.message} (falling back to m35 payload)",
                    context,
                )
            }
        }

        /** m36: cached PathClassLoader over the installed microG guest APK (first hit wins). */
        @Volatile
        private var microGResultClCache: ClassLoader? = null

        private fun microGResultClassLoader(context: Context): ClassLoader? {
            microGResultClCache?.let { return it }
            return runCatching {
                val filesDir = File(context.filesDir, "vms")
                val candidates = filesDir.listFiles().orEmpty()
                    .flatMap { vmDir -> File(vmDir, "rootfs/data/app").listFiles().orEmpty().toList() }
                    .filter { it.isDirectory && it.name.startsWith("com.google.android.gms") }
                    .map { File(it, "base.apk") }
                    .filter { it.exists() && it.length() > 0 }
                val apk = candidates.firstOrNull() ?: return null
                PathClassLoader(apk.absolutePath, ClassLoader.getSystemClassLoader()).also {
                    microGResultClCache = it
                    VirtualSpaceDebugger.log(
                        "FRESH_STUB",
                        "m36: microG result classloader ready (${apk.name})",
                        context,
                    )
                }
            }.getOrNull()
        }

        /**
         * Milestone 34: when ConsentSignInActivity / GoogleApiActivity is short-circuited, mint a
         * real Play Games token via :vgms microG AuthManager for the calling game + a VM Google
         * account. m34 honesty rules: idTokenLen==0 is FAILED, never OK, and is NOT cached — the
         * next instant-OK retries (capped). Runs for EVERY guest (Modern Ops parity — its flow
         * shows GoogleApiActivity, never ConsentSignIn).
         *
         * @param waitForCompletion If true, runs synchronously and waits for the priming to
         *   complete (or timeout). Used by BaseStubActivity to prevent race condition where the
         *   game binds to GamesConnect before priming finishes. If false, runs asynchronously
         *   (legacy behavior for busy-slot path).
         */
        fun primePlayGamesAuth(
            hostContext: android.content.Context,
            callerPkg: String?,
            sourceIntent: Intent?,
            waitForCompletion: Boolean = false,
        ) {
            val pkg = callerPkg
                ?: VirtualSpaceRuntime.activeGuest?.packageName
                ?: sourceIntent?.getStringExtra("callingPackage")
                ?: sourceIntent?.`package`
                ?: return
            val key = "games-auth:$pkg"
            if (!gamesAuthPrimedKeys.add(key)) return
            val attempts = gamesAuthAttempts.merge(pkg, 1, Int::plus) ?: 1
            if (VgmsServiceStubPolicy.attemptsExhausted(attempts)) {
                VirtualSpaceDebugger.warn(
                    "GAMES_AUTH",
                    "m34: Play Games priming attempts exhausted for $pkg (no idToken mintable — see earlier FAILED lines)",
                    hostContext,
                )
                return
            }

            val guest = VirtualSpaceRuntime.activeGuest
            val vmId = guest?.vmId?.takeIf { it.isNotBlank() } ?: "default"
            val account = VirtualAccountManager.getAccounts("com.google").firstOrNull()
                ?: VirtualAccountManager.getAccounts(null).firstOrNull()
            if (account == null) {
                VirtualSpaceDebugger.warn(
                    "GAMES_AUTH",
                    "m34: no VM Google account to prime Games auth for $pkg",
                    hostContext,
                )
                return
            }
            val callerApk = guest?.apkPath.orEmpty()
            // Extract serverClientId from the consent/sign-in intent extras when present, else
            // from the guest's own Play Games meta-data (needed for a real JWT ID token mint).
            val metaClientId: String? = runCatching {
                val pi = hostContext.packageManager.getPackageInfo(
                    pkg,
                    android.content.pm.PackageManager.GET_META_DATA,
                )
                val metaData: android.os.Bundle? = pi.applicationInfo?.metaData
                val keys = listOf(
                    "com.google.android.gms.games.SERVER_CLIENT_ID",
                    "com.google.android.gms.games.serverClientId",
                    "server_client_id",
                )
                keys.firstNotNullOfOrNull { key -> metaData?.getString(key) }
            }.getOrNull()
            val serverClientId: String = listOf(
                sourceIntent?.getStringExtra("com.google.android.gms.auth.CLIENT_ID"),
                sourceIntent?.getStringExtra("client_id"),
                sourceIntent?.getStringExtra("serverClientId"),
            ).firstOrNull { candidate -> !candidate.isNullOrBlank() } ?: metaClientId ?: ""
            val scopesCsv = listOf(
                "https://www.googleapis.com/auth/games",
                "https://www.googleapis.com/auth/games_lite",
                "openid",
                "email",
                "profile",
            ).joinToString(" ")

            VirtualSpaceDebugger.log(
                "GAMES_AUTH",
                "m34: priming Play Games auth for $pkg account=${account.name} scopes=games+openid idTokenRequested=true (wait=$waitForCompletion)",
                hostContext,
            )

            val primingTask = Runnable {
                val res = VirtualMicroGClient.performGoogleSignInSync(
                    hostContext = hostContext.applicationContext,
                    vmId = vmId,
                    callerPkg = pkg,
                    callerApk = callerApk,
                    account = account,
                    serverClientId = serverClientId,
                    scopesCsv = scopesCsv,
                    requestIdToken = true,
                    requestServerAuthCode = false,
                    forceRefreshToken = false,
                )
                // m34 honesty gate: idTokenLen==0 is FAILED, never OK — and NOT cached.
                val acceptable = VgmsServiceStubPolicy.isPrimedAcceptable(res.success, res.idToken.length)
                if (acceptable) {
                    VirtualSpaceDebugger.log(
                        "GAMES_AUTH",
                        "m34: Play Games auth OK for $pkg email=${res.email} idTokenLen=${res.idToken.length} accessTokenLen=${res.accessToken.length}",
                        hostContext,
                    )
                } else {
                    val reason = if (!res.success) {
                        res.errorMessage
                    } else {
                        "idTokenLen=0 (no server client id in intent extras or guest meta-data — games_lite flow needs only accessToken; GamesConnect stub armed via :vgms)"
                    }
                    VirtualSpaceDebugger.warn(
                        "GAMES_AUTH",
                        "m34: Play Games auth FAILED for $pkg: $reason (idTokenLen=${res.idToken.length} accessTokenLen=${res.accessToken.length})",
                        hostContext,
                    )
                    // Allow a retry on the next ConsentSignIn / GoogleApiActivity attempt
                    gamesAuthPrimedKeys.remove(key)
                }
            }

            if (waitForCompletion) {
                // Run synchronously with a timeout to prevent race condition with GamesConnect bind
                val latch = CountDownLatch(1)
                gamesAuthExecutor.execute {
                    try {
                        primingTask.run()
                    } finally {
                        latch.countDown()
                    }
                }
                // Wait up to 15 seconds for priming to complete
                if (!latch.await(15, TimeUnit.SECONDS)) {
                    VirtualSpaceDebugger.warn(
                        "GAMES_AUTH",
                        "m34: Play Games priming timed out for $pkg after 15s (race condition risk with GamesConnect)",
                        hostContext,
                    )
                }
            } else {
                gamesAuthExecutor.execute(primingTask)
            }
        }
    }
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (javaClass.name.startsWith("com.paradox.vm.vspace.StubActivity")) {
            val guest = VirtualSpaceRuntime.activeGuest
            // v2.13: a task Android restored for us carries the guest's FragmentState. Resolving an
            // obfuscated guest fragment name against the host class loader throws
            // Fragment$InstantiationException ("Unable to instantiate fragment ug9"), which killed the
            // 13:21 launch. Detect the restored-task shape and remove the task instead of continuing
            // into a frame with no live guest behind it.
            val restoredFragments = savedInstanceState?.containsKey("android:fragments") == true ||
                savedInstanceState?.containsKey("android:support:fragments") == true
            if (StubActivityRegistry.isStaleRestoredStub(
                    hasActiveGuest = guest != null,
                    hasRestoredFragmentState = restoredFragments,
                    hasWrappedTargetIntent = intent?.hasExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT) == true,
                )
            ) {
                VirtualSpaceDebugger.warn(
                    "STALE_STUB",
                    "v2.13: ${javaClass.simpleName} resumed a restored task with no live guest " +
                        "(fragmentsRestored=$restoredFragments). Removing the task instead of showing " +
                        "a frame no process is drawing.",
                    applicationContext,
                )
                finishAndRemoveTask()
                return
            }
            val wrapped = runCatching {
                intent?.setExtrasClassLoader(VirtualSpaceRuntime::class.java.classLoader)
                intent?.getParcelableExtra<Intent>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT)
            }.getOrNull()
            if (guest == null && wrapped != null) {
                // Milestone 29/30/33/34/35: ConsentSignIn + GamesSignIn + GoogleApiActivity — no
                // full microG bootstrap. m34: prime Play Games auth via :vgms for EVERY instant-OK'd
                // auth stub (ConsentSignIn AND GoogleApiActivity — Modern Ops parity), honesty gate:
                // idTokenLen==0 -> FAILED, never cached. m35: return the RESULT_OK payload microG's
                // own GamesSignInActivity returns (EXTRA_ACCOUNT) so the SDK's retry handshake works.
                val targetClass = wrapped.component?.className.orEmpty()
                if (targetClass.contains("ConsentSignInActivity") ||
                    targetClass.contains("consent.Consent") ||
                    targetClass.contains("GamesSignInActivity") ||
                    targetClass.contains("GoogleApiActivity")
                ) {
                    val isGamesAuth = targetClass.contains("ConsentSignInActivity") ||
                        targetClass.contains("consent.Consent") ||
                        targetClass.contains("GamesSignInActivity")
                    // Fresh stub (no active guest): wait for priming to complete to avoid
                    // race condition where game binds GamesConnect before GamesConnect is armed.
                    primePlayGamesAuth(
                        applicationContext,
                        callerPkg = null,
                        sourceIntent = wrapped,
                        waitForCompletion = true,
                    )
                    VirtualSpaceDebugger.log(
                        "FRESH_STUB",
                        "m35: instant-OK $targetClass (skip microG bootstrap; prime=${if (isGamesAuth) "consent" else "googleapi"}; wait=true)",
                        applicationContext,
                    )
                    setResult(Activity.RESULT_OK, buildGamesAuthStubResult(isGamesAuth, this))
                    finish()
                    return
                }
                // Milestone 26: Cross-guest stubs (e.g. :vgms microG firing
                // org.microg.gms.auth.consent.ConsentSignInActivity for Play Games sign-in) used to
                // land in a slot WITHOUT a loaded guest and were dismissed as "resurrected stale" —
                // the OAuth consent / login screen never appeared and games hung on loading forever!
                // Recover by bootstrapping the target guest APK in THIS slot (same machinery as the
                // launch trampoline) and re-dispatching the wrapped target intent.
                if (bootstrapCrossGuestAndRedispatch(wrapped)) {
                    return
                }
            }
            if (guest == null) {
                // Stale task resurrected by Android after a previous process died — close silently so it never blocks a new launch!
                VirtualSpaceDebugger.warn(
                    "FRESH_STUB",
                    "Dismissing resurrected stale ${javaClass.simpleName} (old target=${wrapped?.component?.className})",
                    applicationContext,
                )
                finishAndRemoveTask()
                return
            }
            // Milestone 29/30/33/34/35: same instant-OK for ConsentSignIn / GamesSignIn /
            // GoogleApiActivity in a busy slot hosting a different guest (game process). m34
            // primes Games auth for BOTH stub kinds (Modern Ops hits GoogleApiActivity, never
            // ConsentSignIn). m35: RESULT_OK carries microG's EXTRA_ACCOUNT payload.
            val busyTargetClass = wrapped?.component?.className.orEmpty()
            if (busyTargetClass.contains("ConsentSignInActivity") ||
                busyTargetClass.contains("consent.Consent") ||
                busyTargetClass.contains("GamesSignInActivity") ||
                busyTargetClass.contains("GoogleApiActivity")
            ) {
                val isGamesAuth = busyTargetClass.contains("ConsentSignInActivity") ||
                    busyTargetClass.contains("consent.Consent") ||
                    busyTargetClass.contains("GamesSignInActivity")
                // Busy slot: run priming async to avoid blocking the game's UI thread.
                // The game may bind GamesConnect before priming completes, but the stub
                // will capture the callback and deliver it once primed (m35).
                primePlayGamesAuth(
                    applicationContext,
                    callerPkg = guest.packageName,
                    sourceIntent = wrapped,
                    waitForCompletion = false,
                )
                VirtualSpaceDebugger.log(
                    "FRESH_STUB",
                    "m35: instant-OK $busyTargetClass in busy slot (active=${guest.packageName}, prime=${if (isGamesAuth) "consent" else "googleapi"}; wait=false)",
                    applicationContext,
                )
                setResult(Activity.RESULT_OK, buildGamesAuthStubResult(isGamesAuth, this))
                finish()
                return
            }
            // Milestone 26: Cross-guest stub landing in a slot that hosts a DIFFERENT live guest —
            // the target class (e.g. microG consent/login UI) cannot load from this guest's
            // ClassLoader, so relaunch the target guest via its trampoline in the NEXT slot instead
            // of crashing with STUB_NOT_UNWRAPPED!
            val targetGuestPkg = intent?.getStringExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_GUEST_PKG)?.takeIf { it.isNotBlank() }
                ?: wrapped?.component?.packageName?.takeIf { it.isNotBlank() }
            if (targetGuestPkg != null && targetGuestPkg != guest.packageName &&
                relaunchCrossGuestViaTrampoline(wrapped, targetGuestPkg)
            ) {
                return
            }
            val detail = "StubActivity (${javaClass.simpleName}) ran without unwrapping! target=${wrapped?.component?.className} hiddenApi=${VirtualSpaceRuntime.hiddenApiUnlocked}"
            VirtualSpaceDebugger.recordCrash(
                context = applicationContext,
                guestLabel = guest.label,
                guestPkg = guest.packageName,
                stage = "STUB_NOT_UNWRAPPED",
                throwable = IllegalStateException(detail),
                extraDetail = detail,
            )
            VirtualSpaceCrashActivity.openFromCrash(
                context = applicationContext,
                guestLabel = guest.label,
                guestPkg = guest.packageName,
                apkPath = guest.apkPath,
                errorTitle = "Activity hook did not intercept launch",
                throwable = IllegalStateException(detail),
                slotIndex = VirtualSpaceRuntime.activeSlot,
            )
            finishAndRemoveTask()
        }
    }

    // m34: Play Games auth priming moved to the companion as [primePlayGamesAuth] so the
    // VirtualSpaceHooks GoogleApiActivity path can trigger it too (Modern Ops parity).

    /**
     * Milestone 26: Bootstraps the VM-installed guest that owns [wrapped]'s target Activity inside
     * THIS slot process and re-dispatches the intent. Returns false when there is nothing to
     * bootstrap (no target package / already attempted / APK not found in any VM store) so the
     * caller falls back to the legacy stale-stub dismissal.
     */
    private fun bootstrapCrossGuestAndRedispatch(wrapped: Intent): Boolean {
        val targetPkg = intent?.getStringExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_GUEST_PKG)?.takeIf { it.isNotBlank() }
            ?: wrapped.component?.packageName?.takeIf { it.isNotBlank() }
            ?: return false
        val appCtx = applicationContext
        val params = VirtualSpaceRuntime.resolveVmGuestLaunchParams(
            File(appCtx.filesDir, "vms"),
            targetPkg,
            VirtualSpaceRuntime.currentProcessLibSubdir(),
        ) ?: return false
        if (!VirtualSpaceRuntime.tryMarkCrossGuestBootstrap(targetPkg)) return false
        val slotIndex = StubActivityRegistry.slotIndexForStubClassName(javaClass.name)
        val targetClass = wrapped.component?.className.orEmpty()

        VirtualSpaceDebugger.log(
            "FRESH_STUB",
            "Cross-guest stub recovery: bootstrapping $targetPkg in :vp$slotIndex for ${targetClass.substringAfterLast('.')}",
            appCtx,
        )
        setContentView(buildCrossGuestSplashView(params.label, targetPkg))

        Thread(
            {
                try {
                    val preload = VirtualSpaceRuntime.prepareGuestPreload(
                        hostContext = appCtx,
                        vmId = params.vmId,
                        guestPkg = targetPkg,
                        guestLabel = params.label,
                        apkPath = params.apkPath,
                        splitPaths = params.splitPaths,
                        libDir = params.libDir,
                        dataDir = params.dataDir,
                        preferredActivity = targetClass,
                        slot = slotIndex,
                    )
                    if (isFinishing || isDestroyed) return@Thread
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        try {
                            VirtualSpaceRuntime.finalizeGuestOnMainThread(appCtx, preload, slotIndex)
                            VirtualSpaceDebugger.log(
                                "FRESH_STUB",
                                "Cross-guest bootstrap OK ($targetPkg in :vp$slotIndex) — re-dispatching $targetClass",
                                appCtx,
                            )
                            // Milestone 27: The naive re-dispatch (startActivity(wrapped)) died
                            // silently on-device (log 2026-12-01 09:50:52 + 09:51:29): the ATMS
                            // rewrite re-wraps it into the SAME stub class the finishing
                            // BaseStubActivity instance occupies (singleTask launchMode), so the
                            // system delivered the consent intent to a finishing activity and it was
                            // dropped — consent never showed and the game stayed stuck on loading!
                            // Dispatch through a FRESH standard stub instance instead: a new
                            // component + standard launchMode guarantees a NEW LaunchActivityItem
                            // which the now-installed mH hook unwraps straight into the real
                            // consent/login activity!
                            val redispatch = Intent(appCtx, StubActivityRegistry.standardStubForSlot(slotIndex)).apply {
                                putExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT, wrapped)
                                runCatching {
                                    intent?.getParcelableExtra<ActivityInfo>(VirtualSpaceRuntime.EXTRA_STUB_TARGET_ACTIVITY_INFO)
                                }.getOrNull()?.let { originalAi ->
                                    putExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_ACTIVITY_INFO, originalAi)
                                }
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(redispatch)
                            finish()
                        } catch (t: Throwable) {
                            VirtualSpaceDebugger.warn(
                                "FRESH_STUB",
                                "Cross-guest bootstrap handoff failed for $targetPkg: ${t.javaClass.simpleName}: ${t.message}",
                                appCtx,
                            )
                            finishAndRemoveTask()
                        }
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        VirtualSpaceDebugger.warn(
                            "FRESH_STUB",
                            "Cross-guest bootstrap preload failed for $targetPkg: ${t.javaClass.simpleName}: ${t.message}",
                            appCtx,
                        )
                        finishAndRemoveTask()
                    }
                }
            },
            "paradox-crossguest-vp$slotIndex",
        ).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    /**
     * Milestone 26: Relaunches a cross-guest target (e.g. VM microG consent/login UI) from a slot
     * already hosting a DIFFERENT guest, by starting the target guest's launch trampoline in the
     * NEXT slot with the exact launch parameters from the VM store. Foreground activity -> no
     * background-activity-launch restriction. Returns false when the target guest is not installed
     * in any VM store (caller keeps the legacy STUB_NOT_UNWRAPPED crash path).
     */
    private fun relaunchCrossGuestViaTrampoline(wrapped: Intent?, targetGuestPkg: String): Boolean {
        if (wrapped == null) return false
        val appCtx = applicationContext
        val params = VirtualSpaceRuntime.resolveVmGuestLaunchParams(
            File(appCtx.filesDir, "vms"),
            targetGuestPkg,
            VirtualSpaceRuntime.currentProcessLibSubdir(),
        ) ?: return false
        if (!VirtualSpaceRuntime.tryMarkCrossGuestBootstrap(targetGuestPkg)) return false
        val slotIndex = StubActivityRegistry.slotIndexForStubClassName(javaClass.name)
        val nextSlot = (slotIndex + 1) % StubActivityRegistry.SLOT_COUNT
        val targetClass = wrapped.component?.className.orEmpty()
        val trampolineIntent = Intent(this, StubActivityRegistry.trampolineForSlot(nextSlot)).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
            )
            putExtra(VirtualSpaceRuntime.EXTRA_VM_ID, params.vmId)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_PKG, targetGuestPkg)
            putExtra(VirtualSpaceRuntime.EXTRA_GUEST_LABEL, params.label)
            putExtra(VirtualSpaceRuntime.EXTRA_APK_PATH, params.apkPath)
            putExtra(VirtualSpaceRuntime.EXTRA_SPLIT_PATHS, params.splitPaths)
            putExtra(VirtualSpaceRuntime.EXTRA_LIB_DIR, params.libDir)
            putExtra(VirtualSpaceRuntime.EXTRA_DATA_DIR, params.dataDir)
            putExtra(VirtualSpaceRuntime.EXTRA_TARGET_ACTIVITY, targetClass)
            putExtra(VirtualSpaceRuntime.EXTRA_SLOT, nextSlot)
        }
        VirtualSpaceDebugger.log(
            "FRESH_STUB",
            "Cross-guest busy-slot relaunch: $targetGuestPkg/$targetClass -> trampoline :vp$nextSlot",
            appCtx,
        )
        startActivity(trampolineIntent)
        finish()
        return true
    }

    private fun buildCrossGuestSplashView(guestLabel: String, guestPkg: String): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
        }
        root.addView(
            TextView(this).apply {
                text = "Loading $guestLabel"
                setTextColor(Color.parseColor("#0D1B2A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(24), 0, dp(24), dp(8))
            },
        )
        root.addView(
            TextView(this).apply {
                text = "Preparing isolated VM sandbox ($guestPkg)..."
                setTextColor(Color.parseColor("#546E7A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(dp(24), 0, dp(24), dp(18))
            },
        )
        root.addView(
            ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#00BCD4"))
            },
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        return root
    }
}

class StubActivityP0 : BaseStubActivity()
class StubActivityP0SingleTop : BaseStubActivity()
class StubActivityP0SingleTask : BaseStubActivity()
class StubActivityP0Portrait : BaseStubActivity()
class StubActivityP0Landscape : BaseStubActivity()

class StubActivityP1 : BaseStubActivity()
class StubActivityP1SingleTop : BaseStubActivity()
class StubActivityP1SingleTask : BaseStubActivity()
class StubActivityP1Portrait : BaseStubActivity()
class StubActivityP1Landscape : BaseStubActivity()

class StubActivityP2 : BaseStubActivity()
class StubActivityP2SingleTop : BaseStubActivity()
class StubActivityP2SingleTask : BaseStubActivity()
class StubActivityP2Portrait : BaseStubActivity()
class StubActivityP2Landscape : BaseStubActivity()

class StubActivityP3 : BaseStubActivity()
class StubActivityP3SingleTop : BaseStubActivity()
class StubActivityP3SingleTask : BaseStubActivity()
class StubActivityP3Portrait : BaseStubActivity()
class StubActivityP3Landscape : BaseStubActivity()
