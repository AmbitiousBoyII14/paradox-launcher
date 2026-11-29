package app.lawnchair.paradox

import app.lawnchair.LawnchairApp
import app.lawnchair.paradox.root.RootCore
import app.lawnchair.paradox.vm.ParadoxVmModule
import app.lawnchair.paradox.vm.RootCoreVmPrivilegeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Paradox Launcher application entry point.
 *
 * Extends [LawnchairApp] to initialise RootCore asynchronously at startup
 * and register the lazy :modules:paradox-vm engine bridge without spawning
 * background threads unless a user boots a virtual Android guest.
 */
class ParadoxLauncherApp : LawnchairApp() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        RootCore.attachContext(this)
        ParadoxVmModule.register(this, RootCoreVmPrivilegeBridge)
        // Initialise RootCore off the main thread; status flows via StateFlow.
        appScope.launch {
            RootCore.initialise()
        }
    }
}
