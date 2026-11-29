package app.lawnchair.paradox

import app.lawnchair.LawnchairApp
import app.lawnchair.paradox.root.RootCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Paradox Launcher application entry point.
 *
 * Extends [LawnchairApp] to initialise RootCore asynchronously at startup.
 * Root detection is non-blocking: the launcher UI is available immediately
 * regardless of whether root or Shizuku access is granted.
 */
class ParadoxLauncherApp : LawnchairApp() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        RootCore.attachContext(this)
        // Initialise RootCore off the main thread; status flows via StateFlow.
        appScope.launch {
            RootCore.initialise()
        }
    }
}
