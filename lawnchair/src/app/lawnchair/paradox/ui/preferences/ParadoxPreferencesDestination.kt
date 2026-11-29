package app.lawnchair.paradox.ui.preferences

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.lawnchair.paradox.root.RootCore
import app.lawnchair.paradox.theme.ParadoxTheme
import app.lawnchair.ui.preferences.components.layout.ClickableIcon
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup

/**
 * Composable snippet injected into the Lawnchair preferences dashboard.
 *
 * Shows the RootCore card only when root is detected; on non-rooted devices
 * the card shows a "not available" state without crashing or exposing options.
 */
@Composable
fun ParadoxPreferencesSection(onNavigateToRootCore: () -> Unit) {
    val rootState by RootCore.rootState.collectAsState()
    val isRooted = rootState == RootCore.RootState.Granted

    PreferenceGroup(heading = "Paradox") {
        ClickablePreference(
            label = "RootCore",
            description = if (isRooted) "Root access active" else "Root not available on this device",
            icon = {
                Icon(
                    Icons.Outlined.Security,
                    contentDescription = null,
                    tint = if (isRooted) {
                        ParadoxTheme.colorSuccess
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(24.dp),
                )
            },
            onClick = onNavigateToRootCore,
        )
    }
}
