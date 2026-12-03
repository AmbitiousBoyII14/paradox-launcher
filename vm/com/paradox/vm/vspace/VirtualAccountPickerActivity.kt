/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Parcel
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/**
 * Isolated In-VM Account Picker & Google Sign-In Dialog replacing Android's host
 * `ChooseTypeAndAccountActivity` and host Google Play Services `AuthSignInActivity`.
 *
 * Ensures guest apps NEVER see host phone Gmail accounts. When invoked for Google Sign-In
 * (`EXTRA_IS_GOOGLE_SIGN_IN = true`, e.g. from `SignInHubActivity` in Qwen Studio / games),
 * picking a VM account mints a real Google OAuth2 + JWT ID Token via `:vgms` microG Services
 * and returns the authentic `SignInAccount` + `GoogleSignInAccount` `Bundle` back to the guest!
 */
class VirtualAccountPickerActivity : Activity() {

    companion object {
        const val EXTRA_VM_ID = "com.paradox.vm.picker.VM_ID"
        const val EXTRA_ALLOWABLE_TYPES = "com.paradox.vm.picker.ALLOWABLE_TYPES"
        const val EXTRA_IS_GOOGLE_SIGN_IN = "com.paradox.vm.picker.IS_GOOGLE_SIGN_IN"
        const val EXTRA_CALLER_PKG = "com.paradox.vm.picker.CALLER_PKG"
        const val EXTRA_CALLER_APK = "com.paradox.vm.picker.CALLER_APK"
        const val EXTRA_CONFIG_BYTES = "com.paradox.vm.picker.CONFIG_BYTES"
        const val EXTRA_NONCE = "com.paradox.vm.picker.NONCE"
    }

    @Volatile private var signingIn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val vmId = intent.getStringExtra(EXTRA_VM_ID).orEmpty().ifBlank {
            VirtualSpaceRuntime.activeGuest?.vmId.orEmpty().ifBlank { "default" }
        }
        val isGoogleSignIn = intent.getBooleanExtra(EXTRA_IS_GOOGLE_SIGN_IN, false)
        val callerPkg = intent.getStringExtra(EXTRA_CALLER_PKG).orEmpty()
        val callerApk = intent.getStringExtra(EXTRA_CALLER_APK).orEmpty()
        val configBytes = intent.getByteArrayExtra(EXTRA_CONFIG_BYTES)
        val nonce = intent.getStringExtra(EXTRA_NONCE).orEmpty()

        VirtualAccountManager.initForVm(applicationContext, vmId)

        val allowedTypes = intent.getStringArrayExtra(EXTRA_ALLOWABLE_TYPES)?.toSet()
            ?: intent.getStringArrayExtra("allowableAccountTypes")?.toSet()
            ?: if (isGoogleSignIn) setOf("com.google") else emptySet()

        val allAccounts = VirtualAccountManager.listStoredAccounts().filter { acc ->
            allowedTypes.isEmpty() || acc.type in allowedTypes
        }

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#800D1B2A"))
            setPadding(dp(24), dp(36), dp(24), dp(36))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(22).toFloat()
            }
            setPadding(dp(22), dp(22), dp(22), dp(18))
        }

        val badge = TextView(this).apply {
            text = if (isGoogleSignIn) "PARADOX VM · MICROG SIGN-IN" else "PARADOX VM · ISOLATED ACCOUNTS"
            setTextColor(Color.parseColor("#00ACC1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.1f
        }
        card.addView(badge)

        val title = TextView(this).apply {
            text = if (isGoogleSignIn) "Sign in with VM Account" else "Choose a VM Account"
            setTextColor(Color.parseColor("#0D1B2A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(4))
        }
        card.addView(title)

        val subtitle = TextView(this).apply {
            text = if (allAccounts.isEmpty()) {
                "No accounts added inside this VM yet. Host phone accounts are isolated. Open microG Services inside Paradox VM to sign in."
            } else {
                "Showing only accounts signed in inside this VM (host phone accounts are hidden)."
            }
            setTextColor(Color.parseColor("#546E7A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(14))
        }
        card.addView(subtitle)

        val progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(14))
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#00BCD4"))
        }
        val progressLabel = TextView(this).apply {
            text = "Authenticating via VM microG..."
            setTextColor(Color.parseColor("#00838F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        progressRow.addView(spinner, LinearLayout.LayoutParams(dp(24), dp(24)))
        progressRow.addView(progressLabel)
        card.addView(progressRow)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (allAccounts.isNotEmpty()) {
            val scroll = ScrollView(this)
            for (acc in allAccounts) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#F4FAFB"))
                        setStroke(dp(1), Color.parseColor("#B2EBF2"))
                        cornerRadius = dp(14).toFloat()
                    }
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setOnClickListener {
                        if (signingIn) return@setOnClickListener
                        if (!isGoogleSignIn) {
                            val result = Intent().apply {
                                putExtra(AccountManager.KEY_ACCOUNT_NAME, acc.name)
                                putExtra(AccountManager.KEY_ACCOUNT_TYPE, acc.type)
                            }
                            setResult(RESULT_OK, result)
                            finish()
                        } else {
                            signingIn = true
                            listBox.alpha = 0.5f
                            progressRow.visibility = View.VISIBLE
                            progressLabel.text = "Signing in as ${acc.name}..."
                            performMicroGSignIn(
                                vmId = vmId,
                                callerPkg = callerPkg,
                                callerApk = callerApk,
                                account = Account(acc.name, acc.type),
                                configBytes = configBytes,
                                nonce = nonce,
                                onError = { msg ->
                                    signingIn = false
                                    listBox.alpha = 1f
                                    progressRow.visibility = View.GONE
                                    subtitle.text = "Sign-in failed: $msg"
                                    subtitle.setTextColor(Color.parseColor("#C62828"))
                                },
                            )
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }

                row.addView(
                    TextView(this).apply {
                        text = acc.name
                        setTextColor(Color.parseColor("#0D1B2A"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    },
                )
                row.addView(
                    TextView(this).apply {
                        text = acc.type
                        setTextColor(Color.parseColor("#00838F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    },
                )
                listBox.addView(row, lp)
            }
            scroll.addView(listBox)
            card.addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#00838F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E0F7FA"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        card.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        root.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        setContentView(root)
    }

    private fun performMicroGSignIn(
        vmId: String,
        callerPkg: String,
        callerApk: String,
        account: Account,
        configBytes: ByteArray?,
        nonce: String,
        onError: (String) -> Unit,
    ) {
        VirtualMicroGClient.performGoogleSignInAsync(
            hostContext = applicationContext,
            vmId = vmId,
            callerPkg = callerPkg,
            callerApk = callerApk,
            account = account,
            nonce = nonce,
            configParcelBytes = configBytes,
        ) { res ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val rawBytes = res.signInExtrasBytes
                if (res.success && rawBytes != null && rawBytes.isNotEmpty()) {
                    val resultIntent = Intent()
                    // Keep the Bundle lazily parceled (classLoader = null) so :main never tries to
                    // instantiate guest-only GMS SafeParcelables; SignInHubActivity in :vpX will
                    // unparcel SignInAccount & GoogleSignInAccount using its own ClassLoader!
                    val p = Parcel.obtain()
                    try {
                        p.unmarshall(rawBytes, 0, rawBytes.size)
                        p.setDataPosition(0)
                        val lazyBundle = p.readBundle(null)
                        if (lazyBundle != null) {
                            resultIntent.replaceExtras(lazyBundle)
                        }
                    } finally {
                        p.recycle()
                    }
                    setResult(RESULT_OK, resultIntent)
                    finish()
                } else {
                    onError(res.errorMessage.ifBlank { "Unable to mint Google sign-in token via VM microG" })
                }
            }
        }
    }
}
