/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

/**
 * paradox-vm-2: per-game capability verdicts.
 *
 * The recurring problem across every log pair so far is that "stuck / crashes / won't sign in" is
 * really four independent layers, and the VM only ever reported them in scattered log lines:
 *
 *   1. LICENCE      — Play licensing bind + `checkLicense` result
 *   2. INSTALL      — installer package / install-source attestation
 *   3. GAMES        — Play Games `GamesConnectService` sign-in
 *   4. ID_TOKEN     — a server-verifiable JWT (`idTokenLen > 0`)
 *
 * Zombie Catchers failed 1 and 3, Modern Ops only 4, Takashi none of them but died later in Unity.
 * This class turns those observations into one explicit verdict per layer, and — importantly — never
 * claims a layer passed when it was only *served*. A bind that resolved is not a licence that was
 * granted, which is exactly the mistake `LicensingStubBinder` used to make.
 */
object GmsCapabilityReport {

    enum class Verdict {
        /** The guest never exercised this layer in this run. */
        NOT_EXERCISED,
        /** Served/answered by the back-end, but the guest has not yet told us it was satisfied. */
        SERVED,
        /** A real, guest-visible success (e.g. a token with non-zero length). */
        OK,
        /** Explicitly failed — the guest will almost certainly hang or bail out. */
        FAILED,
        /** The layer cannot succeed in a virtual space at all (licensing under real GMS). */
        STRUCTURALLY_IMPOSSIBLE,
    }

    data class Layer(
        val name: String,
        val verdict: Verdict,
        val detail: String,
    )

    data class Report(
        val guestPkg: String,
        val backend: String,
        val layers: List<Layer>,
    ) {
        /** One line the UI can show without any interpretation. */
        fun headline(): String {
            val failures = layers.filter { it.verdict == Verdict.FAILED || it.verdict == Verdict.STRUCTURALLY_IMPOSSIBLE }
            return if (failures.isEmpty()) {
                "$backend: all exercised layers OK for $guestPkg"
            } else {
                "$backend: ${failures.size} layer(s) blocking $guestPkg — " +
                    failures.joinToString(", ") { "${it.name}(${it.verdict.name.lowercase()})" }
            }
        }
    }

    /**
     * Pure JVM-testable verdict for the licensing layer.
     *
     * @param bindResolved  the VM resolved and served a licensing service binder
     * @param realCompanion true when the bind went to a real store implementation rather than a stub
     * @param licensedResult the guest received an explicit LICENSED callback (iff it transacted)
     * @param backendIsRealGms true when the back-end is genuine GMS pulled from the host device
     */
    internal fun licenceVerdict(
        bindResolved: Boolean,
        realCompanion: Boolean,
        licensedResult: Boolean,
        backendIsRealGms: Boolean,
    ): Layer = when {
        licensedResult -> Layer("licence", Verdict.OK, "guest received LICENSED")
        // Honest and important: with real GMS the answer is NOT_LICENSED by design, because the
        // VM-hosted copy is not the install Play distributed. microG at least answers "retry".
        backendIsRealGms && bindResolved ->
            Layer(
                "licence", Verdict.STRUCTURALLY_IMPOSSIBLE,
                "real GMS answered the licence bind, but Play Licensing is server-side and checks the " +
                    "install Play distributed; a VM-hosted copy cannot pass it. Expect NOT_LICENSED.",
            )
        bindResolved && realCompanion -> Layer("licence", Verdict.SERVED, "real licensing service bound, no result seen")
        bindResolved -> Layer("licence", Verdict.FAILED, "bound to a fallback stub, not a store implementation")
        else -> Layer("licence", Verdict.FAILED, "licence bind did not resolve")
    }

    /** Pure JVM-testable verdict for the Play Games sign-in layer. */
    internal fun gamesVerdict(bindResolved: Boolean, signInDelivered: Boolean, primed: Boolean): Layer = when {
        !bindResolved -> Layer("games", Verdict.FAILED, "GamesConnectService never resolved")
        signInDelivered && primed -> Layer("games", Verdict.OK, "sign-in delivered and primed")
        signInDelivered -> Layer("games", Verdict.SERVED, "synthetic sign-in delivered without a real token")
        else -> Layer("games", Verdict.SERVED, "service bound, guest has not completed sign-in")
    }

    /**
     * Pure JVM-testable verdict for the JWT ID token layer.
     *
     * This is the one layer that decided Modern Ops and Takashi: microG mints OAuth2 access tokens
     * but not Google-signed JWTs, so `idTokenLen == 0` on every run under microG.
     */
    internal fun idTokenVerdict(idTokenLen: Int, accessTokenLen: Int, requested: Boolean): Layer = when {
        !requested && idTokenLen == 0 -> Layer("id_token", Verdict.NOT_EXERCISED, "guest did not request an ID token")
        idTokenLen > 0 -> Layer("id_token", Verdict.OK, "JWT ID token minted ($idTokenLen bytes)")
        accessTokenLen > 0 -> Layer(
            "id_token", Verdict.FAILED,
            "access token only ($accessTokenLen bytes); no server-verifiable JWT. Games that verify the " +
                "ID token server-side will reject sign-in.",
        )
        else -> Layer("id_token", Verdict.FAILED, "no token of any kind")
    }

    /** Pure JVM-testable verdict for install-source attestation. */
    internal fun installVerdict(installerReported: Boolean, backendIsRealGms: Boolean): Layer = when {
        installerReported && !backendIsRealGms -> Layer("install", Verdict.SERVED, "installer reported as Play Store")
        installerReported -> Layer(
            "install", Verdict.STRUCTURALLY_IMPOSSIBLE,
            "real GMS/Play can attest the real install; a VM copy is not it",
        )
        else -> Layer("install", Verdict.FAILED, "installer/install-source not reported")
    }

    fun build(
        guestPkg: String,
        backend: String,
        layers: List<Layer>,
    ): Report = Report(guestPkg, backend, layers)
}
