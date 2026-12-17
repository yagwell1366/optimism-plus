package com.ayaf.personalassistant.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

private val daylight = lightColorScheme(
    primary = Color(0xFF903F30),
    onPrimary = Color(0xFFFFFBF1),
    primaryContainer = Color(0xFFD8C9B0),
    onPrimaryContainer = Color(0xFF282720),
    secondary = Color(0xFF635136),
    onSecondary = Color(0xFFFFFBF1),
    secondaryContainer = Color(0xFFE2D5BF),
    onSecondaryContainer = Color(0xFF282720),
    tertiary = Color(0xFF282720),
    onTertiary = Color(0xFFFFFBF1),
    tertiaryContainer = Color(0xFFE9DFCC),
    onTertiaryContainer = Color(0xFF282720),
    background = Color(0xFFF6F1E5),
    onBackground = Color(0xFF282720),
    surface = Color(0xFFFFFBF1),
    surfaceTint = Color(0xFF635136),
    onSurface = Color(0xFF282720),
    surfaceVariant = Color(0xFFE9DFCC),
    onSurfaceVariant = Color(0xFF594F40),
    surfaceDim = Color(0xFFD8C9B0),
    surfaceBright = Color(0xFFFFFBF1),
    surfaceContainerLowest = Color(0xFFFFFBF1),
    surfaceContainerLow = Color(0xFFF6F1E5),
    surfaceContainer = Color(0xFFE9DFCC),
    surfaceContainerHigh = Color(0xFFE2D5BF),
    surfaceContainerHighest = Color(0xFFD8C9B0),
    inverseSurface = Color(0xFF282720),
    inverseOnSurface = Color(0xFFFFFBF1),
    inversePrimary = Color(0xFFFFB7A1),
    outline = Color(0xFF887D69),
    outlineVariant = Color(0xFFCEBFA7),
    error = Color(0xFFA33222),
    onError = Color(0xFFFFFBF1),
    errorContainer = Color(0xFFF5DCD0),
    onErrorContainer = Color(0xFF621F18)
)

private val night = darkColorScheme(
    primary = Color(0xFFFFAB91),
    onPrimary = Color(0xFF391E14),
    primaryContainer = Color(0xFF40372E),
    onPrimaryContainer = Color(0xFFF5E9D2),
    secondary = Color(0xFFE2C394),
    onSecondary = Color(0xFF352616),
    secondaryContainer = Color(0xFF362F28),
    onSecondaryContainer = Color(0xFFF5E9D2),
    tertiary = Color(0xFFF5E9D2),
    onTertiary = Color(0xFF25221E),
    tertiaryContainer = Color(0xFF302B25),
    onTertiaryContainer = Color(0xFFF5E9D2),
    background = Color(0xFF191815),
    onBackground = Color(0xFFF5E9D2),
    surface = Color(0xFF25221E),
    surfaceTint = Color(0xFFE2C394),
    onSurface = Color(0xFFF5E9D2),
    surfaceVariant = Color(0xFF302B25),
    onSurfaceVariant = Color(0xFFCFC1AC),
    surfaceDim = Color(0xFF191815),
    surfaceBright = Color(0xFF40372E),
    surfaceContainerLowest = Color(0xFF141310),
    surfaceContainerLow = Color(0xFF211E1A),
    surfaceContainer = Color(0xFF29251F),
    surfaceContainerHigh = Color(0xFF302B25),
    surfaceContainerHighest = Color(0xFF40372E),
    inverseSurface = Color(0xFFF5E9D2),
    inverseOnSurface = Color(0xFF25221E),
    inversePrimary = Color(0xFF903F30),
    outline = Color(0xFFA49683),
    outlineVariant = Color(0xFF594F42),
    error = Color(0xFFFFA39B),
    onError = Color(0xFF46130F),
    errorContainer = Color(0xFF60231D),
    onErrorContainer = Color(0xFFFFDAD5)
)

internal fun paperColors(dark: Boolean): ColorScheme = if (dark) night else daylight
