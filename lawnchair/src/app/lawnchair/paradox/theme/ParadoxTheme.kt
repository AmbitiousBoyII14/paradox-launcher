package app.lawnchair.paradox.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Paradox Launcher extended theme.
 *
 * Layered on top of Lawnchair's existing Material You theming to deliver
 * a clean Pixel Launcher / Material You 3 aesthetic for all Paradox-specific
 * screens (RootCore panel, settings overrides, etc.).
 *
 * Base color tokens are inherited from the system Monet engine via
 * [MaterialTheme]; this file only declares Paradox-specific additions.
 */
object ParadoxTheme {

    // Spacing scale matching Pixel Launcher visual density
    val spacingExtraSmall: Dp = 4.dp
    val spacingSmall: Dp = 8.dp
    val spacingMedium: Dp = 16.dp
    val spacingLarge: Dp = 24.dp
    val spacingExtraLarge: Dp = 32.dp

    // Corner radius matching Pixel Launcher's large-radius philosophy
    val cornerSmall: Dp = 8.dp
    val cornerMedium: Dp = 16.dp
    val cornerLarge: Dp = 28.dp
    val cornerExtraLarge: Dp = 36.dp

    // Elevation surface tiers (Material 3 tonal surfaces)
    val elevationLevel0: Dp = 0.dp
    val elevationLevel1: Dp = 1.dp
    val elevationLevel2: Dp = 3.dp
    val elevationLevel3: Dp = 6.dp

    // Status colours (semantic, not Monet-derived)
    val colorSuccess = Color(0xFF4CAF50)
    val colorWarning = Color(0xFFFFC107)
    val colorDanger = Color(0xFFF44336)

    // Text styles for Paradox panels
    val textStylePanelTitle: TextStyle = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp,
    )

    val textStylePanelBody: TextStyle = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.25.sp,
    )

    val textStyleMonospace: TextStyle = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    )
}

/**
 * Extended colours that do NOT exist in Material 3 but are needed by
 * Paradox-specific surfaces (e.g. the root-status dot).
 */
@Immutable
data class ParadoxColorScheme(
    val rootGrantedColor: Color,
    val rootDeniedColor: Color,
    val terminalBackground: Color,
    val terminalForeground: Color,
    val chipSurface: Color,
    val chipContent: Color,
)

val LocalParadoxColors = staticCompositionLocalOf {
    ParadoxColorScheme(
        rootGrantedColor = Color(0xFF4CAF50),
        rootDeniedColor = Color(0xFFF44336),
        terminalBackground = Color(0xFF1A1A1A),
        terminalForeground = Color(0xFF39FF14),
        chipSurface = Color(0x1A6750A4),
        chipContent = Color(0xFF6750A4),
    )
}

/**
 * Wraps content with the Paradox extended theme.
 * Call this around Paradox-specific screens *inside* the existing
 * Lawnchair/Material theme hierarchy so that [MaterialTheme] is still accessible.
 */
@Composable
fun ParadoxThemeProvider(
    darkMode: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = if (darkMode) {
        ParadoxColorScheme(
            rootGrantedColor = Color(0xFF81C784),
            rootDeniedColor = Color(0xFFEF9A9A),
            terminalBackground = Color(0xFF0D0D0D),
            terminalForeground = Color(0xFF39FF14),
            chipSurface = Color(0x1AD0BCFF),
            chipContent = Color(0xFFD0BCFF),
        )
    } else {
        ParadoxColorScheme(
            rootGrantedColor = Color(0xFF388E3C),
            rootDeniedColor = Color(0xFFD32F2F),
            terminalBackground = Color(0xFF1A1A1A),
            terminalForeground = Color(0xFF39FF14),
            chipSurface = Color(0x1A6750A4),
            chipContent = Color(0xFF6750A4),
        )
    }

    CompositionLocalProvider(LocalParadoxColors provides colors) {
        content()
    }
}
