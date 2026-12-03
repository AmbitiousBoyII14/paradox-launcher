/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object ParadoxColors {
    val Background = Color(0xFFF4FAFC)      // Crisp Ice-White
    val Surface = Color(0xFFFFFFFF)         // Pure White Cards & Bars
    val SurfaceVariant = Color(0xFFE6F7FB)  // Soft Cyan Mist
    val Outline = Color(0xFFC6EBF4)         // Clean Cyan-Tinted Border
    val Primary = Color(0xFF00A8CC)         // Vibrant Cyan
    val PrimaryDark = Color(0xFF007C99)     // Deep Ocean Cyan
    val OnPrimary = Color(0xFFFFFFFF)       // Crisp White on Cyan
    val Secondary = Color(0xFF00BFA5)       // Aqua-Mint (Active / Ready / Passed)
    val OnSecondary = Color(0xFFFFFFFF)
    val Tertiary = Color(0xFFF59E0B)        // Warm Amber
    val Error = Color(0xFFE53935)           // Clean Coral Red
    val TextPrimary = Color(0xFF0F1E28)     // Deep Slate Navy (High Contrast)
    val TextSecondary = Color(0xFF546E7A)   // Cool Slate Gray
    val TerminalBg = Color(0xFF0C1A24)      // Clean Dark Cyan-Slate for Shell Output
    val TerminalText = Color(0xFFE6F7FB)    // Crisp Ice-White Shell Text
}

private val WhiteCyanScheme = lightColorScheme(
    primary = ParadoxColors.Primary,
    onPrimary = ParadoxColors.OnPrimary,
    primaryContainer = Color(0xFFD4F4FC),
    onPrimaryContainer = Color(0xFF004F63),
    secondary = ParadoxColors.Secondary,
    onSecondary = ParadoxColors.OnSecondary,
    secondaryContainer = Color(0xFFD1FAF3),
    onSecondaryContainer = Color(0xFF005246),
    tertiary = ParadoxColors.Tertiary,
    onTertiary = Color.White,
    background = ParadoxColors.Background,
    onBackground = ParadoxColors.TextPrimary,
    surface = ParadoxColors.Surface,
    onSurface = ParadoxColors.TextPrimary,
    surfaceVariant = ParadoxColors.SurfaceVariant,
    onSurfaceVariant = ParadoxColors.TextSecondary,
    outline = ParadoxColors.Outline,
    error = ParadoxColors.Error,
    onError = Color.White,
)

@Composable
fun ParadoxVmTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WhiteCyanScheme,
        content = content,
    )
}
