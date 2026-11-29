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
 * Shows live RootCore status (Root uid 0, Shizuku ADB uid 2000, or Standard Shell).
 */
@Composable
fun ParadoxPreferencesSection(
    onNavigateToRootCore: () -> Unit,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
) {
    val privilegeMode by RootCore.privilegeMode.collectAsState()
    val mMSDLPlayerWrapper = MSDLPlayerWrapper.INSTANCE.get(LocalContext.current)

    val subtitle = when (privilegeMode) {
        RootCore.PrivilegeMode.Checking -> "Checking Root & Shizuku…"
        RootCore.PrivilegeMode.Root -> "Root access active (uid 0)"
        RootCore.PrivilegeMode.ShizukuAdb -> "Shizuku privileged shell active (uid 2000)"
        RootCore.PrivilegeMode.StandardShell -> "Standard shell — tap to request Root or Shizuku"
    }

    val iconTint = when (privilegeMode) {
        RootCore.PrivilegeMode.Root -> ParadoxTheme.colorSuccess
        RootCore.PrivilegeMode.ShizukuAdb -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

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
                Text(text = subtitle)
            },
            startWidget = {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Security,
                        contentDescription = null,
                        tint = iconTint,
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
