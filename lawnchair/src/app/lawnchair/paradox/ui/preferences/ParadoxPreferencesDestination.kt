package app.lawnchair.paradox.ui.preferences

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.lawnchair.paradox.root.RootCore
import app.lawnchair.paradox.theme.ParadoxTheme
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceTemplate
import com.android.launcher3.util.MSDLPlayerWrapper
import com.google.android.msdl.data.model.MSDLToken

/**
 * Composable snippet injected into the Lawnchair preferences dashboard.
 *
 * Shows the RootCore card with live root status; on non-rooted devices
 * the card shows a "not available" state without crashing or exposing options.
 */
@Composable
fun ParadoxPreferencesSection(
    onNavigateToRootCore: () -> Unit,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
) {
    val rootState by RootCore.rootState.collectAsState()
    val isRooted = rootState == RootCore.RootState.Granted
    val mMSDLPlayerWrapper = MSDLPlayerWrapper.INSTANCE.get(LocalContext.current)

    PreferenceGroup(
        heading = "Paradox",
        modifier = modifier,
    ) {
        PreferenceTemplate(
            title = {
                Text(
                    text = "RootCore",
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            },
            modifier = Modifier.background(
                if (isSelected) MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp) else Color.Transparent,
            ),
            description = {
                Text(
                    text = if (isRooted) "Root access active" else "Root not available on this device",
                )
            },
            startWidget = {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Security,
                        contentDescription = null,
                        tint = if (isRooted) {
                            ParadoxTheme.colorSuccess
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(24.dp),
                    )
                }
            },
            onClick = {
                mMSDLPlayerWrapper.playToken(MSDLToken.TAP_LOW_EMPHASIS)
                onNavigateToRootCore()
            },
        )
    }
}
