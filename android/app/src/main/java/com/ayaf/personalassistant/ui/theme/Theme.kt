package com.ayaf.personalassistant.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

internal const val DARK_MODE = "dark_mode"
internal val LocalDarkMode = staticCompositionLocalOf { false }

internal val Context.appearancePrefs: SharedPreferences
    get() = getSharedPreferences("app_settings", Context.MODE_PRIVATE)

private val PaperShapes = Shapes(
    extraSmall = RoundedCornerShape(5.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(22.dp)
)

internal fun Window.applyPaperBars(dark: Boolean, colors: ColorScheme) {
    statusBarColor = colors.primaryContainer.toArgb()
    navigationBarColor = colors.surface.toArgb()
    WindowCompat.getInsetsController(this, decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
    }
}

@Composable
fun ComponentActivity.OptimismPlusTheme(content: @Composable () -> Unit) {
    val prefs = remember(this) { appearancePrefs }
    var dark by remember(prefs) { mutableStateOf(prefs.getBoolean(DARK_MODE, false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { settings, key ->
            if (key == DARK_MODE || key == null) dark = settings.getBoolean(DARK_MODE, false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val colors = paperColors(dark)
    SideEffect { window.applyPaperBars(dark, colors) }
    CompositionLocalProvider(LocalDarkMode provides dark) {
        MaterialTheme(colorScheme = colors, typography = Typography, shapes = PaperShapes, content = content)
    }
}
