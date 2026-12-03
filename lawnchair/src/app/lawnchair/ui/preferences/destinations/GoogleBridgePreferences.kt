/*
 * Copyright (C) 2026 Paradox VM Contributors
 *
 * Settings -> Root -> Google.
 *
 * Why this page exists: "Google ain't kickin" is four different failures wearing one coat, and until
 * now the app reported none of them. A guest signs in through this chain, in this order:
 *
 *   1. ACCOUNT   the phone has to tell the VM which Google account to use. vivo hides the account
 *                list from non-system apps, so the ONLY lawful path is the system account chooser.
 *   2. BACKEND   the guest's bind to Play Services has to land somewhere. With no Google packages in
 *                the VM it lands on microG, which mints access tokens but never a Google-signed ID
 *                token — and an ID token is exactly what a game server verifies.
 *   3. TOKEN     the phone itself has to be willing to mint a token for that account. If it refuses,
 *                sign-in cannot work no matter what the VM does.
 *   4. GUESTS    which apps in the VM can use all of the above.
 *
 * Nothing here downloads, bundles or invents a credential. The account list, the token and the Google
 * packages all come from the phone the user is holding.
 */
package app.lawnchair.ui.preferences.destinations

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import com.paradox.vm.launcherhost.LauncherControl
import com.paradox.vm.vspace.GmsCapabilityReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GoogleBridgePreferences(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(LauncherControl.isGoogleBridgeEnabled(context)) }
    var account by remember { mutableStateOf(LauncherControl.pinnedGoogleAccount(context)) }
    var state by remember { mutableStateOf(LauncherControl.googleState(context)) }
    var busy by remember { mutableStateOf(false) }
    var backend by remember { mutableStateOf(LauncherControl.googleBackend(context)) }
    var backendNote by remember { mutableStateOf("") }

    fun refresh(tryMint: Boolean) {
        busy = true
        scope.launch {
            state = withContext(Dispatchers.IO) { LauncherControl.googleState(context, tryMint) }
            busy = false
        }
    }

    // v34: microG is installed from a file the user already has. Nothing is downloaded or bundled.
    val microGPick = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val line = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = java.io.File(context.cacheDir, "microg-pick.apk")
                    context.contentResolver.openInputStream(uri)?.use { i ->
                        tmp.outputStream().use { o -> i.copyTo(o) }
                    }
                    val result = LauncherControl.installMicroGFromFile(context, tmp)
                    tmp.delete()
                    result
                }.getOrElse { "microG install failed: " + (it.message ?: it.javaClass.simpleName) }
            }
            busy = false
            backendNote = line
            backend = LauncherControl.googleBackend(context)
            refresh(tryMint = false)
        }
    }
    var report by remember { mutableStateOf("") }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val name = LauncherControl.onGoogleAccountPicked(context, result.resultCode, result.data)
        if (name != null) {
            account = name
            // v33: linking alone did nothing for the guest — the account has to be mirrored into the
            // VM's own store, or the guest launches with accounts=0 and sits on its Google screen.
            scope.launch {
                val line = withContext(Dispatchers.IO) { LauncherControl.syncAccountIntoVm(context) }
                Toast.makeText(context, line, Toast.LENGTH_LONG).show()
                refresh(tryMint = true)
            }
        } else if (result.resultCode != Activity.RESULT_OK) {
            Toast.makeText(context, "No account selected", Toast.LENGTH_SHORT).show()
        }
        refresh(tryMint = true)
    }

    PreferenceLayout(label = "Google", modifier = modifier) {
        PreferenceGroup(heading = "How this works") {
            Text(
                text = "Google stays on the phone. The VM never bundles Play Services and never " +
                    "invents a credential: your phone's Google account, its token and its own Google " +
                    "packages are what get lent to apps running in the VM.",
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        PreferenceGroup(heading = "1 · Account") {
            ClickablePreference(
                label = when {
                    account != null -> "Linked: $account"
                    else -> "Select Google account"
                },
                subtitle = "Opens your phone's own account chooser. vivo hides the account list from " +
                    "apps, so this is the only way an app can learn which account to use.",
                onClick = {
                    runCatching { picker.launch(LauncherControl.buildGoogleAccountPickerIntent(context)) }
                        .onFailure {
                            Toast.makeText(
                                context,
                                "This ROM has no account chooser: " + (it.message ?: it.javaClass.simpleName),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                },
            )
            if (account != null) {
                ClickablePreference(
                    label = "Send this account into the VM",
                    subtitle = if (state.vmAccounts.isEmpty())
                        "The VM's account store is EMPTY — guests see no account at all"
                    else
                        "In the VM: " + state.vmAccounts.joinToString(", "),
                    onClick = {
                        scope.launch {
                            val line = withContext(Dispatchers.IO) { LauncherControl.syncAccountIntoVm(context) }
                            Toast.makeText(context, line, Toast.LENGTH_LONG).show()
                            refresh(tryMint = false)
                        }
                    },
                )
                ClickablePreference(
                    label = "Forget this account",
                    subtitle = "Guests go back to an empty account store",
                    onClick = {
                        LauncherControl.clearPinnedGoogleAccount(context)
                        account = null
                        refresh(tryMint = false)
                    },
                )
            }
            if (state.accountProblem != null) {
                Text(
                    text = state.accountProblem!!,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        PreferenceGroup(heading = "2 · Phone account bridge (only for the phone back-end)") {
            SwitchPreference(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    LauncherControl.setGoogleBridgeEnabled(context, it)
                    refresh(tryMint = it)
                },
                label = "Lend the phone's Google account to the VM",
                description = "Read-only: the VM asks the phone for tokens for the account YOU picked. " +
                    "No password is ever requested or stored.",
            )
            ClickablePreference(
                label = "Test the connection",
                subtitle = if (busy) "Asking the phone for a token…"
                else "Mints one real token from your phone and reports exactly what it got",
                onClick = { refresh(tryMint = true) },
            )
            Text(
                text = state.headline,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (!state.tokenOk && state.tokenProblem != null) {
                Text(
                    text = "token: " + state.tokenProblem,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Text(
                    text = "UnregisteredOnApiConsole means Google refuses to mint a token for an app " +
                        "that Play did not install — it is not the phone refusing. The account is still " +
                        "linked and the VM still knows who you are; a game that only needs the account " +
                        "name will now work. A game that needs a server-verified token cannot, and no " +
                        "VM can change that. This page stops pretending otherwise.",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }

        PreferenceGroup(heading = "3 · Back-end") {
            Text(
                text = "Two ways to give a guest Play Services. They cannot be mixed — a client like " +
                    "Gmail with a half-present back-end is exactly what produces \"Gmail is trying to " +
                    "use a certain Google Play services that isn't available\". Picking one clears the " +
                    "other out of the VM.",
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            ClickablePreference(
                label = if (backend == LauncherControl.GoogleBackend.MICROG)
                    "✓ microG Services in the VM"
                else "Use microG Services in the VM",
                subtitle = "Open, self-contained, mints its own tokens and needs nothing from the phone. " +
                    "Honest limit: it cannot produce a Google-signed ID token.",
                onClick = {
                    busy = true
                    scope.launch {
                        val line = withContext(Dispatchers.IO) {
                            runCatching {
                                LauncherControl.setGoogleBackend(context, LauncherControl.GoogleBackend.MICROG)
                            }.getOrElse { "failed: " + (it.message ?: it.javaClass.simpleName) }
                        }
                        backend = LauncherControl.googleBackend(context)
                        backendNote = line
                        busy = false
                        refresh(tryMint = false)
                    }
                },
            )
            ClickablePreference(
                label = if (LauncherControl.microGInstalledInVm(context))
                    "Reinstall microG Services from a file"
                else "Install microG Services from a file",
                subtitle = "Pick the microG APK you already have. Not downloaded, not bundled — the " +
                    "bytes are whatever you choose.",
                onClick = { microGPick.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
            )
            ClickablePreference(
                label = if (backend == LauncherControl.GoogleBackend.PHONE_GMS)
                    "✓ Phone's Play Services, copied in"
                else "Use the phone's Play Services instead",
                subtitle = "Copies your phone's own Play Services into the VM. Can mint Google-signed " +
                    "tokens, but only for the copy Play installed — expect UnregisteredOnApiConsole " +
                    "on any token request.",
                onClick = {
                    busy = true
                    scope.launch {
                        val line = withContext(Dispatchers.IO) {
                            runCatching {
                                val switch = LauncherControl.setGoogleBackend(
                                    context, LauncherControl.GoogleBackend.PHONE_GMS,
                                )
                                switch + " · " + LauncherControl.importGoogleFromPhone(context)
                            }.getOrElse { "failed: " + (it.message ?: it.javaClass.simpleName) }
                        }
                        backend = LauncherControl.googleBackend(context)
                        backendNote = line
                        busy = false
                        refresh(tryMint = false)
                    }
                },
            )
            if (LauncherControl.microGInstalledInVm(context) && state.vmAccounts.isNotEmpty()) {
                Text(
                    text = "microG can sign in inside the VM on its own — you do not need the phone account " +
                        "for this back-end. Open microG Services from the VM's guest list to add the account " +
                        "there, and it stays in the VM.",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (backendNote.isNotBlank()) {
                Text(
                    text = backendNote,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            Text(
                text = if (state.importedPackages.isEmpty())
                    "In the VM: none — guests have no Play Services at all"
                else
                    "In the VM: " + state.importedPackages.joinToString(", "),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        if (report.isNotBlank()) {
            PreferenceGroup(heading = "Import report") {
                Text(
                    text = report,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        PreferenceGroup(heading = "What is honest about this") {
            Text(
                text = "Two things cannot be faked, and this page will not pretend otherwise:\n\n" +
                    "• Play LICENSING asks Google's server whether Play distributed this install. A copy " +
                    "pushed into the VM is not that install, so a licence-gated game can still refuse.\n\n" +
                    "• Games that verify a server-signed ID token need the phone to mint one. microG " +
                    "cannot; your phone can, which is exactly why the account above is worth linking.\n\n" +
                    "The verdict below is what this device can actually reach.",
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            val layers = listOf(
                GmsCapabilityReport.licenceVerdict(
                    bindResolved = state.importedPackages.isNotEmpty(),
                    realCompanion = state.importedPackages.isNotEmpty(),
                    licensedResult = false,
                    backendIsRealGms = state.importedPackages.isNotEmpty(),
                ),
                GmsCapabilityReport.gamesVerdict(
                    bindResolved = state.importedPackages.isNotEmpty() || account != null,
                    signInDelivered = state.tokenOk,
                    primed = state.tokenOk,
                ),
                GmsCapabilityReport.idTokenVerdict(
                    idTokenLen = if (state.tokenOk) 1 else 0,
                    accessTokenLen = if (state.tokenOk) 1 else 0,
                    requested = true,
                ),
                GmsCapabilityReport.installVerdict(
                    installerReported = state.bridgeEnabled,
                    backendIsRealGms = state.importedPackages.isNotEmpty(),
                ),
            )
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                for (layer in layers) {
                    Text(
                        text = layer.name.padEnd(10) + layer.verdict.name + " — " + layer.detail,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "A game that still stops at its Google screen after this has hit layer 1 or 2 " +
                        "above — send the crash report and it will say which.",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
        }
    }
}
