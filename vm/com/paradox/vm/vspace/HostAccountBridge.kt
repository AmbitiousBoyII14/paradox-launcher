package com.paradox.vm.vspace

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerCallback
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import java.io.File

/**
 * v2.8: Vivo/OPPO/Xiaomi ROM-compatible Google account bridge.
 *
 * The fundamental problem: Vivo (and many other OEM ROMs) silently block
 * AccountManager.getAccountsByType() for all non-system apps, even when GET_ACCOUNTS
 * is granted. The result is always an empty array — not an exception, just empty —
 * regardless of how many Google accounts are signed in. This is Vivo's privacy policy
 * enforced at the AccountManager IPC level, not something GET_ACCOUNTS overrides.
 *
 * Every reflection path through IAccountManager hits the same wall:
 * - getAccountsByType(String)              → empty (Vivo blocks it)
 * - getAccountsForPackage(String, int, String) → empty (same filter)
 * - getAccountsAsUser(String, int)         → SecurityException (needs INTERACT_ACROSS_USERS_FULL)
 *
 * The only path Vivo allows for non-system apps: the system account PICKER intent
 * (AccountManager.newChooseAccountIntent / Intent("android.accounts.action.CHOOSE_ACCOUNT")).
 * This shows the phone's real account chooser UI; the user taps their Google account;
 * the Activity result carries the account name. We store it in a small prefs file and
 * use it for all subsequent token requests.
 *
 * That is exactly what this class now does:
 *  - [hasPinnedAccount] / [getPinnedAccount]: read the user-selected account name.
 *  - [buildAccountPickerIntent]: returns the system chooser Intent to launch.
 *  - [onPickerResult]: processes the Activity result and pins the name.
 *  - [fetchToken]: uses the pinned account name to request a real auth token from GMS.
 *  - [mirrorHostAccounts]: uses the pinned name instead of trying to list accounts.
 */
internal object HostAccountBridge {

    private const val TAG = "PVM_HOST_ACCT"
    private const val PREFS_FILE = "host_account_bridge.prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PINNED_ACCOUNT = "pinned_account"

    val BRIDGED_TYPES: Set<String> = setOf("com.google")

    /**
     * v33: the token types we ask the phone for, in order of how likely they are to be granted.
     *
     * `oauth2:https://www.googleapis.com/auth/userinfo.email` needs an OAuth client registered for
     * *this* package, and a launcher does not have one — the reference device came back with
     * `AuthenticatorException: UnregisteredOnApiConsole`, which is Google saying "no client for you",
     * not "this phone cannot mint tokens".
     *
     * The order below starts with the request that a Google-signed-in phone is most likely to answer
     * without any per-package registration, then falls back to the scope-based forms. Whichever one
     * succeeds is remembered so later requests skip the failures.
     */
    private val COMMON_TOKEN_TYPES = listOf(
        "androidmarket",                                                   // GMS-provisioned, no client needed
        "oauth2:https://www.googleapis.com/auth/userinfo.profile",
        "oauth2:https://www.googleapis.com/auth/userinfo.email",
        "SID",                                                             // legacy, still answered by GMS
    )

    internal fun shouldBridge(type: String?): Boolean = BRIDGED_TYPES.contains(type.orEmpty())

    // ── persistence ──────────────────────────────────────────────────────────

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    /** Legacy file-based enabled flag — kept for upgrade compatibility. */
    internal fun preferenceFile(context: Context): File = File(context.filesDir, "host_account_bridge.enabled")

    internal fun isEnabled(context: Context): Boolean = runCatching {
        prefs(context).getBoolean(KEY_ENABLED, false) || preferenceFile(context).isFile
    }.getOrDefault(false)

    internal fun setEnabled(context: Context, enabled: Boolean) {
        runCatching {
            prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
            val f = preferenceFile(context)
            if (enabled) { f.parentFile?.mkdirs(); f.writeText("enabled\n") }
            else { f.delete(); purgeBridgedTokens(context) }
        }
    }

    /** The account the user explicitly selected via the system picker. Null = none selected yet. */
    internal fun getPinnedAccount(context: Context): String? =
        prefs(context).getString(KEY_PINNED_ACCOUNT, null)?.takeIf { it.isNotBlank() }

    internal fun hasPinnedAccount(context: Context): Boolean = getPinnedAccount(context) != null

    internal fun pinAccount(context: Context, name: String) {
        prefs(context).edit().putString(KEY_PINNED_ACCOUNT, name).apply()
        Log.i(TAG, "pinned account: $name")
    }

    internal fun clearPinnedAccount(context: Context) {
        prefs(context).edit().remove(KEY_PINNED_ACCOUNT).apply()
    }

    // ── system account picker ─────────────────────────────────────────────────

    /**
     * v2.8: build the Intent that opens the phone's real account chooser.
     *
     * This is the only path Vivo's ROM permits for non-system apps. The system
     * chooser shows the user's real Google accounts; the user taps one; the result
     * comes back via onActivityResult with KEY_ACCOUNT_NAME.
     *
     * We try both APIs:
     *  1. AccountManager.newChooseAccountIntent() — the documented API.
     *  2. Direct Intent("android.accounts.action.CHOOSE_ACCOUNT") — fallback for
     *     ROMs where the AccountManager API is blocked but the Activity is still
     *     accessible.
     */
    internal fun buildAccountPickerIntent(context: Context): Intent {
        // Filter to Google accounts only so the user doesn't see irrelevant accounts.
        val allowedTypes = arrayOf("com.google")
        return runCatching {
            AccountManager.newChooseAccountIntent(
                /* selectedAccount= */ null,
                /* allowableAccounts= */ null,
                /* allowableAccountTypes= */ allowedTypes,
                /* descriptionOverrideText= */ "Select the Google account to connect to Paradox VM",
                /* addAccountAuthTokenType= */ null,
                /* addAccountRequiredFeatures= */ null,
                /* addAccountOptions= */ null,
            )
        }.getOrElse {
            // Fallback: direct Intent (works on some Vivo/OPPO builds).
            Intent("android.accounts.action.CHOOSE_ACCOUNT").apply {
                putExtra("allowedAccountTypes", allowedTypes)
            }
        }
    }

    /**
     * v2.8: process the result from the system account picker Activity.
     * Returns the account name if the user selected one, null if they cancelled.
     */
    internal fun onPickerResult(context: Context, resultCode: Int, data: Intent?): String? {
        if (resultCode != android.app.Activity.RESULT_OK) return null
        val name = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return null
        if (name.isBlank()) return null
        pinAccount(context, name)
        return name
    }

    // ── probe / diagnosis ─────────────────────────────────────────────────────

    internal fun probe(context: Context): Probe {
        if (!isEnabled(context)) return Probe(false, emptyList(), "bridging is off (opt-in required)")
        // v2.8: on Vivo/OPPO ROMs, getAccountsByType always returns empty for non-system apps.
        // The only reliable source is the account the user explicitly pinned via the picker.
        val pinned = getPinnedAccount(context)
        if (pinned != null) return Probe(true, listOf(pinned), null)

        // Try the standard AccountManager path anyway — works on stock Android / some ROMs.
        if (!hasAccountsPermission(context)) {
            return Probe(true, emptyList(), "account permission not granted")
        }
        val am = runCatching { AccountManager.get(context) }.getOrNull()
            ?: return Probe(true, emptyList(), "host AccountManager unavailable")
        val accounts = runCatching {
            am.getAccountsByType("com.google").map { it.name }
        }.getOrElse { emptyList() }
        if (accounts.isNotEmpty()) return Probe(true, accounts, null)

        // Nothing worked — this is a Vivo-style ROM. Tell the user what to do.
        return Probe(
            true,
            emptyList(),
            "tap \"Select Google account\" to let this phone's account picker choose your account",
        )
    }

    internal data class Probe(val enabled: Boolean, val accounts: List<String>, val problem: String?)

    internal fun hasAccountsPermission(context: Context): Boolean = runCatching {
        context.packageManager.checkPermission(
            "android.permission.GET_ACCOUNTS",
            context.packageName,
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    internal data class Diagnose(
        val permission: String,
        val accountManager: String,
        val accounts: String,
        val direct: String = "",
        val pinned: String = "",
    )

    internal fun diagnose(context: Context): Diagnose {
        val perm = if (hasAccountsPermission(context)) "granted" else
            "DENIED — Android settings > Apps > Paradox VM > Permissions > allow Contacts/Accounts"

        val am = runCatching { AccountManager.get(context) }.getOrNull()
        val amLine = if (am == null) "unavailable" else "ok (${am.javaClass.simpleName})"

        val accounts = if (am == null) "not queried" else runCatching {
            val list = am.getAccountsByType("com.google")
            if (list.isEmpty()) {
                val all = am.getAccounts().map { "${it.type}:${it.name}" }
                "0 google accounts; all visible accounts = " + (all.joinToString(", ").ifBlank { "none" })
            } else {
                list.joinToString(", ") { it.name }
            }
        }.getOrElse { "query threw ${it.javaClass.simpleName}: ${it.message}" }

        // v2.8: report the pinned account separately — this is the actual usable value.
        val pinned = getPinnedAccount(context)
            ?.let { "pinned: $it (via system picker)" }
            ?: "none pinned yet — tap 'Select Google account'"

        val direct = runCatching {
            realGoogleAccounts().let { names ->
                if (names.isEmpty()) "0 google accounts (direct service)" else names.joinToString(", ")
            }
        }.getOrElse { "direct service error: ${it.javaClass.simpleName}" }

        return Diagnose(perm, amLine, accounts, direct, pinned)
    }

    // ── account list (best-effort, Vivo-aware) ────────────────────────────────

    /**
     * v2.8: try to read Google accounts from IAccountManager without cross-user permission.
     * On Vivo this always returns empty — that is expected. The pinned account path is used
     * instead. Kept here so stock-Android devices still benefit from the direct read.
     */
    internal fun realGoogleAccounts(): List<String> {
        val svc = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "account")
                as? android.os.IBinder ?: return emptyList()
            val stub = Class.forName("android.accounts.IAccountManager\$Stub")
            stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        }.getOrNull() ?: return emptyList()

        // Try user-scoped paths only (no INTERACT_ACROSS_USERS_FULL needed).
        for (methodName in listOf("getAccountsForPackage", "getAccountsByType")) {
            val result = runCatching {
                val method = svc.javaClass.methods.firstOrNull { it.name == methodName }
                    ?: return@runCatching emptyList<String>()
                val args: Array<Any?> = when (method.parameterCount) {
                    1 -> arrayOf("com.google")
                    2 -> arrayOf("com.google", android.os.Process.myUid())
                    3 -> arrayOf("com.google", android.os.Process.myUid(), "com.paradox.vm")
                    else -> return@runCatching emptyList()
                }
                @Suppress("UNCHECKED_CAST")
                (method.invoke(svc, *args) as? Array<Account>)?.map { it.name } ?: emptyList()
            }.getOrElse { emptyList() }
            if (result.isNotEmpty()) return result
        }
        return emptyList()
    }

    // ── mirror / token ────────────────────────────────────────────────────────

    internal fun mirrorHostAccounts(context: Context, manager: VirtualAccountManager): MirrorResult {
        if (!isEnabled(context)) return MirrorResult(0, 0, "bridging is off")

        // v2.8: prefer the pinned account (works on Vivo); fall back to list read.
        val pinnedName = getPinnedAccount(context)
        val hostAccounts: List<Account> = when {
            pinnedName != null -> listOf(Account(pinnedName, "com.google"))
            else -> {
                val names = realGoogleAccounts()
                if (names.isNotEmpty()) {
                    names.map { Account(it, "com.google") }
                } else {
                    val am = runCatching { AccountManager.get(context) }.getOrNull()
                        ?: return MirrorResult(0, 0, "host AccountManager unavailable")
                    runCatching { am.getAccountsByType("com.google").toList() }
                        .getOrElse { return MirrorResult(0, 0, "host accounts not readable: ${it.javaClass.simpleName}") }
                }
            }
        }

        if (hostAccounts.isEmpty()) {
            return MirrorResult(0, 0, "no Google account found — use 'Select Google account' picker first")
        }

        var added = 0; var existed = 0
        for (acct in hostAccounts) {
            val already = manager.listStoredAccounts("com.google").any { it.name == acct.name }
            if (already) { existed++; continue }
            val ok = runCatching {
                manager.addAccountExplicitly(
                    name = acct.name, type = "com.google", password = null,
                    extras = mapOf("host_bridged" to "true", "host_package" to context.packageName),
                )
            }.getOrDefault(false)
            if (ok) added++ else existed++
            Log.i(TAG, "mirror ${acct.name}: ${if (ok) "added" else "already present / failed"}")
        }
        return MirrorResult(added, existed, null)
    }

    internal data class MirrorResult(val added: Int, val existed: Int, val problem: String?)

    internal fun fetchToken(
        context: Context,
        accountName: String,
        tokenType: String,
        timeoutMs: Long = 12_000L,
    ): TokenResult {
        if (!isEnabled(context)) return TokenResult(null, "bridging is off")
        val am = runCatching { AccountManager.get(context) }.getOrNull()
            ?: return TokenResult(null, "host AccountManager unavailable")
        val account = Account(accountName, "com.google")

        val blocker = java.util.concurrent.CountDownLatch(1)
        var token: String? = null
        var failure: String? = null

        val callback = AccountManagerCallback<Bundle> { future ->
            runCatching {
                val b = future.result
                if (future.isCancelled) {
                    failure = "consent cancelled"
                } else if (b?.getBoolean("android.accounts.KEY_ACCOUNT_ACCESS_GRANTED", true) == false) {
                    failure = "account access denied"
                } else {
                    token = b?.getString(AccountManager.KEY_AUTHTOKEN)
                    if (token == null) failure = b?.getString(AccountManager.KEY_ERROR_MESSAGE) ?: "no token returned"
                }
            }.onFailure { failure = it.javaClass.simpleName + ": " + it.message }
            blocker.countDown()
        }

        val started = runCatching {
            @Suppress("DEPRECATION")
            am.getAuthToken(account, tokenType, null, true, callback, null)
        }
        if (started.isFailure) return TokenResult(null, "getAuthToken threw: ${started.exceptionOrNull()?.message}")
        if (!blocker.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return TokenResult(null, "timed out after ${timeoutMs}ms")
        }
        return if (token != null) TokenResult(token, null) else TokenResult(null, failure ?: "no token")
    }

    internal data class TokenResult(val token: String?, val problem: String?)

    internal fun defaultTokenType(): String = COMMON_TOKEN_TYPES.first()

    internal fun tokenTypesToTry(): List<String> = COMMON_TOKEN_TYPES

    private const val KEY_LAST_GOOD_TYPE = "last_good_token_type"

    internal fun rememberGoodTokenType(context: Context, type: String) {
        prefs(context).edit().putString(KEY_LAST_GOOD_TYPE, type).apply()
    }

    internal fun lastGoodTokenType(context: Context): String? =
        prefs(context).getString(KEY_LAST_GOOD_TYPE, null)?.takeIf { it.isNotBlank() }

    /**
     * v33: try every token type until one is actually granted, and report each failure.
     *
     * This is what turns "Account linked, but this phone would not mint a token /
     * UnregisteredOnApiConsole" into either a working token or a precise, complete reason.
     */
    internal fun fetchAnyToken(context: Context, accountName: String, timeoutMs: Long = 12_000L): TokenResult {
        if (!isEnabled(context)) return TokenResult(null, "bridging is off")
        val tried = StringBuilder()
        lastGoodTokenType(context)?.let { cached ->
            val first = fetchToken(context, accountName, cached, timeoutMs)
            if (!first.token.isNullOrBlank()) return first
            tried.append(cached).append(": ").append(first.problem).append("; ")
        }
        for (type in COMMON_TOKEN_TYPES) {
            val res = fetchToken(context, accountName, type, timeoutMs)
            if (!res.token.isNullOrBlank()) {
                rememberGoodTokenType(context, type)
                Log.i(TAG, "token minted with type=$type")
                return res
            }
            tried.append(type).append(": ").append(res.problem).append("; ")
            Log.i(TAG, "token type $type refused: ${res.problem}")
        }
        val summary = if (tried.contains("UnregisteredOnApiConsole")) {
            "Google refused every token type (UnregisteredOnApiConsole): this build is not the copy " +
                "Play installed, and it has no OAuth client of its own. The phone can still sign in " +
                "normally; only the token hand-off is blocked. Tried: " + tried
        } else {
            "No token: " + tried
        }
        return TokenResult(null, summary)
    }

    internal fun purgeBridgedTokens(context: Context) {
        clearPinnedAccount(context)
        runCatching { File(context.filesDir, "vms").let { if (!it.isDirectory) return } }
        Log.i(TAG, "bridging disabled: cached bridged tokens will not be re-minted")
    }
}
